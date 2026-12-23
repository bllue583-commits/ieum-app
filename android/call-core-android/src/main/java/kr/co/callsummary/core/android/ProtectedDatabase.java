package kr.co.callsummary.core.android;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.AtomicFile;
import android.util.Base64;
import kr.co.callsummary.core.CoreException;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Bounded sealed persistence for the existing SQLite SQL/trigger contract.
 * SQLite is memory-only, including temp tables. All tables (commands, history, receipts,
 * metadata and BLOBs) are sealed together before an outer transaction reports success.
 * This is not SQLCipher or field-level searchable encryption. It is deliberately bounded
 * ([MAX_PLAIN_BYTES], or what [plainLimit] allows a store) and does not automatically migrate, erase, or open a legacy plaintext store.
 */
public final class ProtectedDatabase implements AutoCloseable {
    public interface Work<T>{T run();}
    public interface CommitDecider<T>{boolean commit(T result);}
    public interface LegacyPaths { List<File> legacyDatabaseFiles(String name); }
    private static final Map<String,State> STORES=new HashMap<>();
    private static final Map<SQLiteDatabase,State> BY_DATABASE=new IdentityHashMap<>();
    /** The write line of a store without a line of its own ([plainLimit]). */
    public static final int MAX_PLAIN_BYTES=16*1024*1024;
    /** v5.8 (design v5.7 10절): what every build from v5.8 on reads, whatever the write line is now: a store written while the
     * line was higher must still open after it was lowered, or when the settings that hold it cannot be read. */
    public static final int MAX_READ_BYTES=32*1024*1024;
    private static final int STEP_BYTES=24*1024*1024;
    private static final Map<String,Integer> LIMITS=new java.util.concurrent.ConcurrentHashMap<>();
    /** v5.8: the write line of the store [name]: 16, 24 or 32 MiB. In force from its next write. */
    public static void plainLimit(String name,int bytes){name(name);
        if(bytes!=MAX_PLAIN_BYTES&&bytes!=STEP_BYTES&&bytes!=MAX_READ_BYTES)throw error("TEXT_STORE_LIMIT_INVALID");LIMITS.put(name,bytes);}
    public static int plainLimit(String name){Integer n=LIMITS.get(name);return n==null?MAX_PLAIN_BYTES:n;}
    /** The line for a store set to [set] whose last sealed state has [had] plain bytes: never below the step that state is on.
     * A lowered line (or lost settings) then stops nothing: it is back in force once the store is under it again. */
    static int lineFor(int set,long had){return Math.max(set,had<=MAX_PLAIN_BYTES?MAX_PLAIN_BYTES:had<=STEP_BYTES?STEP_BYTES:MAX_READ_BYTES);}
    public static final int MAX_ROW_BYTES=1024*1024;
    private static final String TAG="ProtectedDatabase";
    /** Measurement only (no content): every open call, every decrypt-and-restore of a sealed file, every Keystore lookup. */
    private static final AtomicInteger OPENS=new AtomicInteger(),RESTORES=new AtomicInteger(),KEY_CHECKS=new AtomicInteger();
    private static volatile long lastStateMs=-1,lastTransactionMs=-1;
    public static int openCount(){return OPENS.get();}
    public static int restoreCount(){return RESTORES.get();}
    public static int keyCheckCount(){return KEY_CHECKS.get();}
    /** How long the last State creation (read, decrypt, restore or first schema) took, or -1 before any. */
    public static long lastStateMs(){return lastStateMs;}
    public static long lastTransactionMs(){return lastTransactionMs;}
    /** v3.8 r18 (DESIGN_V7 4.1 S4): the store refused a write or an open for its size (the capacity code below).
     * Callers often swallow the exception; these counts and times do not go away with it (measurement only, no content).
     * Counted per cause and store: [CAPACITY_TOTAL] (the byte line, [plainLimit], or the 100,000 row limit of the whole store) or [CAPACITY_ROW]
     * (one row over 1 MiB), with the store name as given to open. */
    public static final String CAPACITY_CODE="TEXT_STORE_CAPACITY_REQUIRES_REVIEW";
    public static final String CAPACITY_TOTAL="TOTAL",CAPACITY_ROW="ROW";
    private static final java.util.concurrent.atomic.AtomicLong CAPACITY_FAILURES=new java.util.concurrent.atomic.AtomicLong();
    private static final Map<String,java.util.concurrent.atomic.AtomicLong> CAPACITY_BY=new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String,Long> CAPACITY_LAST=new java.util.concurrent.ConcurrentHashMap<>();
    private static final ThreadLocal<String> CAPACITY_KIND=new ThreadLocal<>();
    private static volatile long lastCapacityMs=-1;
    private static volatile Runnable capacityListener;
    /** Capacity refusals in this process so far, all causes and stores. */
    public static long capacityFailures(){return CAPACITY_FAILURES.get();}
    /** Refusals of one cause ([CAPACITY_TOTAL] or [CAPACITY_ROW]) in one store ([name], as given to open) in this process. */
    public static long capacityFailures(String kind,String name){java.util.concurrent.atomic.AtomicLong n=CAPACITY_BY.get(kind+":"+name);return n==null?0:n.get();}
    /** Wall time of the last refusal of that cause in that store in this process, or -1. */
    public static long lastCapacityFailureMs(String kind,String name){Long t=CAPACITY_LAST.get(kind+":"+name);return t==null?-1:t;}
    /** Wall time of the last capacity refusal in this process, or -1. */
    public static long lastCapacityFailureMs(){return lastCapacityMs;}
    /** Told after each capacity refusal, on the refusing thread while the store is locked: it must only hand the work on. */
    public static void onCapacityFailure(Runnable listener){capacityListener=listener;}
    private static CoreException capacity(String kind){CAPACITY_KIND.set(kind);return error(CAPACITY_CODE);}
    private static void noteCapacity(CoreException e,File path){
        String kind=CAPACITY_KIND.get();CAPACITY_KIND.remove();
        if(e==null||!CAPACITY_CODE.equals(e.code))return;
        long now=System.currentTimeMillis();String key=(kind==null?CAPACITY_TOTAL:kind)+":"+storeName(path);
        CAPACITY_FAILURES.incrementAndGet();lastCapacityMs=now;
        CAPACITY_BY.computeIfAbsent(key,k->new java.util.concurrent.atomic.AtomicLong()).incrementAndGet();CAPACITY_LAST.put(key,now);
        Runnable l=capacityListener;if(l!=null)try{l.run();}catch(RuntimeException ignored){}
    }
    private static volatile String lastRecovery;
    /** What the last open did with left-over .new/.bak files (r9-1), as codes joined by ':' (PROMOTED_NEW, DROPPED_NEW,
     * PROMOTED_BAK, DROPPED_BAK, FAILED), then forgets it; null when nothing was left over since the last call. No content. */
    public static String takeRecovery(){synchronized(STORES){String r=lastRecovery;lastRecovery=null;RECOVERY_BY_NAME.clear();return r;}}
    /** The same for one store [name] only (r12-4, DESIGN_V4 2.4-2): the call store's code is not the card file's. Forgets
     * that store's code; the others stay. */
    public static String takeRecovery(String name){synchronized(STORES){return RECOVERY_BY_NAME.remove(name);}}
    private static final Map<String,String> RECOVERY_BY_NAME=new HashMap<>();
    /** The store name of a sealed file ([file] in reverse). */
    private static String storeName(File path){String n=path.getName();return n.endsWith(".sealed")?n.substring(0,n.length()-7):n;}
    private final State state;
    private boolean closed;
    private ProtectedDatabase(State state){this.state=state;}
    public static File file(Context context,String name){
        name(name);return new File(new File(context.getNoBackupFilesDir(),"protected-databases-v1"),name+".sealed");
    }
    public static List<File> legacyFiles(Context context,String name){
        List<File> files=new ArrayList<>();File base=context.getDatabasePath(name);
        for(String suffix:new String[]{"","-wal","-shm","-journal"})files.add(new File(base.getPath()+suffix));
        if(context instanceof LegacyPaths)files.addAll(((LegacyPaths)context).legacyDatabaseFiles(name));
        return files;
    }
    private static void name(String name){if(!name.matches("[A-Za-z0-9_.-]{1,96}"))throw error("TEXT_STORE_NAME_INVALID");}
    public static ProtectedDatabase open(Context context,String name,String schema){
        Context app=context.getApplicationContext();File path=file(app,name);
        synchronized(STORES){
            try{
                for(File old:legacyFiles(app,name))if(old.exists())throw error("TEXT_STORE_LEGACY_REVIEW_REQUIRED");
                String identity=path.getCanonicalPath();State s=STORES.get(identity);
                OPENS.incrementAndGet();
                if(s==null){
                    long t0=System.nanoTime();
                    s=new State(path,schema);s.requireReady();STORES.put(identity,s);BY_DATABASE.put(s.db,s);
                    lastStateMs=(System.nanoTime()-t0)/1_000_000L;android.util.Log.i(TAG,"state ms="+lastStateMs);
                }
                // The key was proved when this state was made; a later open does not ask the Keystore again (r8-1).
                s.requireReady();s.refs++;return new ProtectedDatabase(s);
            }catch(CoreException e){throw e;}catch(Exception e){throw error("TEXT_STORE_OPEN_FAILED");}
        }
    }
    public SQLiteDatabase database(){if(closed)throw error("TEXT_STORE_CLOSED");return state.db;}
    /** Still usable: not closed, not held for review. A process-lifetime holder drops a handle that is not. */
    public boolean usable(){synchronized(STORES){if(closed)return false;}return !state.held&&state.db.isOpen();}
    /** True the first time [tag] is asked for on this in-memory state (schema checks once per loaded state, r8-1).
     * A state read again from disk starts with none. [markDone] after the step succeeded. */
    public boolean needs(String tag){synchronized(state){return !state.done.contains(tag);}}
    /** Inside a transaction the mark counts only when the outer transaction commits (a rolled-back CREATE is not "done"). */
    public void markDone(String tag){synchronized(state){if(state.depth>0)state.pendingDone.add(tag);else state.done.add(tag);}}
    public <T>T transaction(Work<T> work){if(closed)throw error("TEXT_STORE_CLOSED");return state.transaction(work);}
    /** Shared transaction boundary for relay modules that use the same SQLiteDatabase handle. */
    public static <T>T transaction(SQLiteDatabase database,Work<T> work){
        State s; synchronized(STORES){s=BY_DATABASE.get(database);}
        if(s==null){ // Protocol libraries can still be tested against their isolated memory DB.
            memoryOnly(database);
            database.beginTransaction();try{T r=work.run();database.setTransactionSuccessful();return r;}finally{database.endTransaction();}
        }
        return s.transaction(work);
    }
    public static <T>T conditionalTransaction(SQLiteDatabase database,Work<T> work,CommitDecider<T> decider){
        State s;synchronized(STORES){s=BY_DATABASE.get(database);}
        if(s==null){memoryOnly(database);database.beginTransaction();try{T r=work.run();if(decider.commit(r))database.setTransactionSuccessful();return r;}finally{database.endTransaction();}}
        return s.transaction(work,decider);
    }
    public static <T>T read(SQLiteDatabase database,Work<T> work){
        State s;synchronized(STORES){s=BY_DATABASE.get(database);}if(s==null){memoryOnly(database);return work.run();}
        synchronized(s){s.requireReady();return work.run();}
    }
    /** Capability gate; actual Keystore/OEM/personal-data acceptance remains separate. */
    public static void requireSealedPersistence(SQLiteDatabase database){
        State s;synchronized(STORES){s=BY_DATABASE.get(database);}
        if(s==null)throw error("TEXT_STORE_PROTECTED_PORT_REQUIRED");
        synchronized(s){s.requireReadyFull();}
    }
    @Override public void close(){
        synchronized(STORES){if(closed)return;closed=true;if(--state.refs==0){
            STORES.remove(state.identity);BY_DATABASE.remove(state.db);state.close();
        }}
    }
    private static CoreException error(String code){return new CoreException(code);}
    private static void memoryOnly(SQLiteDatabase db){if(!":memory:".equals(db.getPath()))throw error("TEXT_STORE_UNREGISTERED_DISK_DATABASE");}
    private static byte[] digest(byte[] data)throws Exception{return MessageDigest.getInstance("SHA-256").digest(data);}
    private static String sha(byte[] data)throws Exception{return hex(digest(data));}
    private static String hex(byte[] h){StringBuilder s=new StringBuilder();for(byte b:h)s.append(String.format(Locale.ROOT,"%02x",b));return s.toString();}
    private static String quote(String identifier){return "\""+identifier.replace("\"","\"\"")+"\"";}
    private static byte[] readBounded(InputStream in,int maximum)throws IOException{
        ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] buffer=new byte[8192];int n;
        try{while((n=in.read(buffer))!=-1){if(out.size()+n>maximum)throw capacity(CAPACITY_TOTAL);out.write(buffer,0,n);}return out.toByteArray();}
        finally{Arrays.fill(buffer,(byte)0);}
    }
    /** The SHA-256 of a sealed file, read in pieces (v5.8: no second copy of the store in memory for it). */
    private static String shaOf(InputStream in,int maximum)throws Exception{
        MessageDigest d=MessageDigest.getInstance("SHA-256");byte[] buffer=new byte[1<<16];long total=0;int n;
        while((n=in.read(buffer))!=-1){total+=n;if(total>maximum)throw capacity(CAPACITY_TOTAL);d.update(buffer,0,n);}return hex(d.digest());
    }
    /** The SHA-256 of a sealed file that is exactly [head] and then [body]; null when it is anything else. */
    private static String shaIfSame(InputStream in,byte[] head,byte[] body)throws Exception{
        MessageDigest d=MessageDigest.getInstance("SHA-256");byte[] buffer=new byte[1<<16];int at=0,n;
        while((n=in.read(buffer))!=-1){
            if((long)at+n>(long)head.length+body.length)return null;
            for(int i=0;i<n;i++,at++)if(buffer[i]!=(at<head.length?head[at]:body[at-head.length]))return null;
            d.update(buffer,0,n);
        }
        return at==head.length+body.length?hex(d.digest()):null;
    }
    private static final class State {
        final String identity,alias;final byte[] aad;final File path;final AtomicFile atomic;
        final SQLiteDatabase db;final KeystoreTextKeys keys=new KeystoreTextKeys();
        final RandomAccessFile lockFile;final FileChannel lockChannel;final FileLock lock;
        int refs,depth;volatile boolean held;boolean rollbackOnly;byte[] lastHash,keyProof;long lastLength=-1;String cipherHash;
        /** Key proved for this state; reads then do not ask the Keystore again. Cleared when a write finds the key gone or changed. */
        volatile boolean verified;
        /** total_changes() and main schema_version when the memory DB last matched [lastHash]: equal means no snapshot is needed. */
        long sealedChanges=-1,sealedSchema=-1;
        final Set<String> done=new HashSet<>(),pendingDone=new HashSet<>();
        State(File path,String schema)throws Exception{
            this.path=path;identity=path.getCanonicalPath();alias="callsummary.text.v1."+sha(identity.getBytes(StandardCharsets.UTF_8));
            aad=("IEUM_SQL_SNAPSHOT_V1\n"+identity).getBytes(StandardCharsets.UTF_8);
            File dir=path.getParentFile();if(!dir.isDirectory()&&!dir.mkdirs())throw error("TEXT_STORE_DIRECTORY_FAILED");
            lockFile=new RandomAccessFile(new File(path.getPath()+".lock"),"rw");lockChannel=lockFile.getChannel();
            FileLock acquired;try{acquired=lockChannel.tryLock();}catch(Exception e){lockChannel.close();lockFile.close();throw error("TEXT_STORE_BUSY");}
            if(acquired==null){lockChannel.close();lockFile.close();throw error("TEXT_STORE_BUSY");}lock=acquired;
            atomic=new AtomicFile(path);db=SQLiteDatabase.create(null);
            try{
                db.execSQL("PRAGMA temp_store=MEMORY");db.setForeignKeyConstraintsEnabled(true);
                // Configure once before the handle is shared. Existing authenticated snapshots
                // retain their immutable DELETE triggers, which must also run for REPLACE.
                db.execSQL("PRAGMA recursive_triggers=ON");
                boolean existing=path.exists()||new File(path+".bak").exists()||new File(path+".new").exists();
                if(existing){
                    SecretKey key=existingKey();if(key==null)throw error("TEXT_STORE_KEY_UNAVAILABLE");
                    recoverArtifacts(key);
                    byte[] encoded;try(InputStream in=readMainPreservingArtifacts()){encoded=readBounded(in,MAX_READ_BYTES+128);}
                    RESTORES.incrementAndGet();
                    byte[] plain=unseal(encoded,key);try{String fileHash=sha(encoded);encoded=null;int opened=restore(db,plain);LeanStats ls=leanStats(storeName(path));ls.opened=opened;ls.plainBytes=plain.length;matched(plain);keyProof=sealProof(key);cipherHash=fileHash;verified=true;sealedNow();}finally{Arrays.fill(plain,(byte)0);}
                }else{
                    if(schema==null)throw error("TEXT_STORE_NOT_INITIALIZED");
                    for(String statement:schema.split("\n-- statement-break\n"))db.execSQL(statement);
                    byte[] plain=snapshot(db,line());try{SecretKey key=keys.existing(alias);if(key==null)key=keys.createForEmptyStore(alias);if(key==null)throw error("TEXT_STORE_KEY_UNAVAILABLE");persist(plain,key);matched(plain);keyProof=sealProof(key);verified=true;sealedNow();}finally{Arrays.fill(plain,(byte)0);}
                }
            }catch(Exception e){close();if(e instanceof CoreException){noteCapacity((CoreException)e,path);throw e;}throw error("TEXT_STORE_AUTHENTICATION_OR_OPEN_FAILED");}
        }
        /** The byte line of this store's writes now. */
        int line(){return lineFor(plainLimit(storeName(path)),lastLength);}
        /** v5.8: the plain bytes of the last sealed state are kept as their length and SHA-256, not as a copy of the store. */
        void matched(byte[] plain)throws Exception{lastHash=digest(plain);lastLength=plain.length;}
        byte[] sealProof(SecretKey key)throws Exception{
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.ENCRYPT_MODE,key);cipher.updateAAD(aad);
            byte[] encrypted=cipher.doFinal("IEUM_TEXT_KEY_CHECK".getBytes(StandardCharsets.UTF_8));byte[] proof=new byte[13+encrypted.length];proof[0]=1;System.arraycopy(cipher.getIV(),0,proof,1,12);System.arraycopy(encrypted,0,proof,13,encrypted.length);return proof;
        }
        void prove(SecretKey key){if(keyProof==null)return;byte[] proof=unseal(keyProof,key);try{if(!Arrays.equals(proof,"IEUM_TEXT_KEY_CHECK".getBytes(StandardCharsets.UTF_8)))throw error("TEXT_STORE_KEY_UNAVAILABLE");}finally{Arrays.fill(proof,(byte)0);}}
        /** Open and not held; the Keystore is asked only until the key was proved once (r8-1). Writes still fetch and prove the key. */
        void requireReady(){if(held||!db.isOpen())throw error("TEXT_STORE_REVIEW_REQUIRED");if(!verified)requireReadyFull();}
        /** Asks the Keystore now (the explicit capability gate and the first use). */
        void requireReadyFull(){if(held||!db.isOpen())throw error("TEXT_STORE_REVIEW_REQUIRED");
            try{SecretKey key=existingKey();if(key==null)throw error("TEXT_STORE_KEY_UNAVAILABLE");prove(key);verified=true;}
            catch(CoreException e){verified=false;throw e;}catch(Exception e){verified=false;throw error("TEXT_STORE_KEY_UNAVAILABLE");}}
        SecretKey existingKey()throws Exception{KEY_CHECKS.incrementAndGet();return keys.existing(alias);}
        long number(String sql){try(Cursor c=db.rawQuery(sql,null)){return c.moveToFirst()?c.getLong(0):-1;}}
        long changes(){return number("SELECT total_changes()");}
        long schemaVersion(){return number("PRAGMA schema_version");}
        void sealedNow(){sealedChanges=changes();sealedSchema=schemaVersion();}
        /** null: lean not decided on this state yet; true: lean proved (this build); false: format 1 for the rest of this state. */
        Boolean leanOk;
        /** v5.2 (DESIGN_V8 13, design v5.2 P1): the bytes the next seal writes. Lean only for a store named in [leanWrites].
         * Before the first lean write of a build, the lean bytes are restored into a fresh memory database and must come back
         * byte for byte. A marker file "<build>:<tries>" is written before the proof and removed when it ends; a process that
         * dies in it (out of memory, say) leaves the marker, and the next process of the same build tries once more; after
         * [PROOF_TRIES] tries (or a proof that did not match or threw an Exception, marked "<build>:mismatch") that build writes format 1. A marker of
         * another build is replaced: a new build proves afresh. Any failure: format 1 (counted), and see [formatOne] (P6). */
        byte[] writeSnapshot(){
            leanThrew=0;String store=storeName(path);LeanStats st=leanStats(store);
            if(!leanStores.contains(store)||Boolean.FALSE.equals(leanOk))return formatOne(st);
            byte[] lean=null;boolean proving=false;
            String build=leanBuild;File proved=new File(path.getPath()+".lean-proved"),running=new File(path.getPath()+".lean-proof");
            try{
                lean=snapshotLean(db,line(),lastLength);
                if(leanOk==null){
                    if(build.equals(readTag(proved)))leanOk=true;
                    else{
                        int tries=proofTries(readTag(running),build);
                        if(tries>=PROOF_TRIES){leanOk=false;st.errors++;android.util.Log.w(TAG,"lean proof failed "+tries+" times in this build; format 1");}
                        else{proving=true;leanOk=proveLean(lean,st,build,tries,proved,running);proving=false;}
                    }
                }
                if(Boolean.TRUE.equals(leanOk)){st.last=2;st.plainBytes=lean.length;byte[] r=lean;lean=null;return r;}
            }catch(CoreException e){
                // The lean bytes over a size line are over it in format 1 too (format 1 is larger): the same refusal.
                if(CAPACITY_CODE.equals(e.code))throw e;
                leanOk=false;st.errors++;CAPACITY_KIND.remove();leanThrew=1;
                // 12/8 review: a proof that throws an Exception is kept as a mismatch here too, not as a try that died. Counted
                // as a try, an earlier process that died in its proof plus this one would let [forcedLean] write format 2
                // unproved later in this open store.
                if(proving)unproven(build,running);
            }catch(Throwable e){
                leanOk=false;st.errors++;CAPACITY_KIND.remove();leanThrew=e instanceof Exception?1:2;android.util.Log.w(TAG,"lean failed: "+e.getClass().getSimpleName()+"; format 1");
                if(proving&&e instanceof Exception)unproven(build,running);
            }finally{if(lean!=null)Arrays.fill(lean,(byte)0);}
            return formatOne(st);
        }
        /** The round trip of [lean] for [build], after [tries] earlier tries: the marker "<build>:<tries+1>" first; same: the
         * proved tag, the marker removed, [LeanStats#proved]; different: "<build>:mismatch", [LeanStats#mismatches]. Throws
         * what the marker write or the round trip throws (the marker then stays). */
        boolean proveLean(byte[] lean,LeanStats st,String build,int tries,File proved,File running)throws IOException{
            long t0=System.nanoTime();
            writeTagOrThrow(running,build+":"+(tries+1));
            boolean same=roundTrips(lean);
            st.proofMs=(System.nanoTime()-t0)/1_000_000L;
            if(same){writeTag(proved,build);running.delete();st.proved++;}
            else{writeTag(running,build+":"+MISMATCH);leanMismatch=true;st.mismatches++;android.util.Log.w(TAG,"lean round trip differs; format 1");}
            return same;
        }
        /** A round trip of this build did not match in this process (the marker keeps it for the next process). */
        boolean leanMismatch;
        /** Format 1. v5.2 P6 (design v5.2 10절): over the byte line ([line]) in format 1, a store this process read as format 2 or
         * last wrote as format 2 writes format 2 instead (counted as [LeanStats#forced]) unless this build's round trip did not
         * match: past the line a fall-back to format 1 (explicit format 1, a proof that died twice, a lean error, no settings)
         * must not stop every write. Format 2 over the line too: that refusal. Any other refusal, or a store never format 2 in
         * this process: as before. */
        byte[] formatOne(LeanStats st){byte[] p;
            try{p=snapshot(db,line());}catch(CoreException e){
                if(e.getCause()!=OVER_BYTES||(st.opened!=2&&st.last!=2)||leanMismatched())throw e;
                CAPACITY_KIND.remove();p=forcedLean(st,e);st.forced++;st.last=2;st.plainBytes=p.length;
                android.util.Log.w(TAG,"format 1 over the line; format 2 written");return p;
            }
            st.last=1;st.plainBytes=p.length;return p;}
        /** This write's format 2 in [writeSnapshot] threw: 0 no, 1 an Exception, 2 an Error. [forcedLean] then does not try again. */
        int leanThrew;
        /** P6's format 2, proved for this build first (the same marker rules as [writeSnapshot]): this build's proved tag: as is;
         * else fewer than [PROOF_TRIES] tries: the round trip, and a mismatch refuses; a build whose proof died twice (a process
         * that died in it) writes without one (better than every write stopped; counted as [LeanStats#errors] too). Format 2
         * over the line too: that refusal. A format 2 or a proof that throws an Exception (a deterministic failure, maybe the very
         * bug the proof is for): "<build>:mismatch" as for a mismatch, counted as [LeanStats#errors]; an Error (out of memory):
         * counted, the marker left to count tries. Either way the format-1 refusal [over] again, counted as a refusal of the whole
         * store as it was. When this write's format 2 already threw in [writeSnapshot] (counted there): that rule, no new try. */
        byte[] forcedLean(LeanStats st,CoreException over){
            String build=leanBuild;File proved=new File(path.getPath()+".lean-proved"),running=new File(path.getPath()+".lean-proof");
            int threw=leanThrew;leanThrew=0;
            if(threw!=0){if(threw==1)unproven(build,running);CAPACITY_KIND.set(CAPACITY_TOTAL);throw over;}
            byte[] lean=null;
            try{
                lean=snapshotLean(db,line(),lastLength);
                boolean same=true;
                if(!build.equals(readTag(proved))){int tries=proofTries(readTag(running),build);
                    if(tries<PROOF_TRIES)same=proveLean(lean,st,build,tries,proved,running);
                    else{st.errors++;android.util.Log.w(TAG,"lean proof died "+tries+" times in this build; format 2 written without one");}}
                if(same){byte[] r=lean;lean=null;return r;}
                leanOk=false;
            }catch(CoreException x){
                if(CAPACITY_CODE.equals(x.code))throw x;
                st.errors++;unproven(build,running);
            }catch(Exception x){
                st.errors++;unproven(build,running);
            }catch(Throwable x){
                st.errors++;android.util.Log.w(TAG,"forced lean failed: "+x.getClass().getSimpleName());
            }finally{if(lean!=null)Arrays.fill(lean,(byte)0);}
            CAPACITY_KIND.set(CAPACITY_TOTAL);throw over;
        }
        /** A format 2 or a proof of [build] that threw an Exception (in [forcedLean], or the proof in [writeSnapshot]): kept as
         * "<build>:mismatch" (format 1, and no forced write, in this build). */
        void unproven(String build,File running){writeTag(running,build+":"+MISMATCH);leanMismatch=true;leanOk=false;
            android.util.Log.w(TAG,"lean proof or forced lean threw; kept as a mismatch in this build");}
        /** This build's round trip did not match (here or in an earlier process of the build); no build known: treated so. */
        boolean leanMismatched(){String build=leanBuild;return leanMismatch||build.isEmpty()||(build+":"+MISMATCH).equals(readTag(new File(path.getPath()+".lean-proof")));}
        /** Bounded raw bytes of a sealed file, or null when it is missing, unreadable or too large. */
        byte[] sealedBytes(File f){if(!f.isFile()||f.length()>MAX_READ_BYTES+128)return null;
            try(InputStream in=new FileInputStream(f)){return readBounded(in,MAX_READ_BYTES+128);}catch(Exception e){CAPACITY_KIND.remove();return null;}}
        /** The bytes pass the AEAD check under [key] and hold a snapshot (the plain text is wiped at once). */
        boolean opens(byte[] encoded,SecretKey key){
            if(encoded==null)return false;
            try{byte[] plain=unseal(encoded,key);try{return plain.length>0&&plain[0]=='{';}finally{Arrays.fill(plain,(byte)0);}}catch(Exception e){return false;}
        }
        /** Left-over files of a write that stopped half way (design v2.8 r9-1, review data #3), decided before the main file is
         * read, with the key already in hand (no key: nothing is touched). A .new that passes the AEAD check and differs from
         * the main file is the newer state and replaces it; any other .new goes. A .bak replaces the main file only when the
         * main file does not pass the check; otherwise it goes. A .bak that does not pass either stays, and the store is held
         * for review as before. What was done is kept for [takeRecovery] (the heartbeat's dbRecovery). */
        void recoverArtifacts(SecretKey key)throws Exception{
            File fresh=new File(path.getPath()+".new"),backup=new File(path.getPath()+".bak");
            if(!fresh.exists()&&!backup.exists())return;
            List<String> done=new ArrayList<>();
            byte[] main=sealedBytes(path);boolean mainOk=opens(main,key);
            try{
                if(fresh.exists()){
                    byte[] staged=sealedBytes(fresh);
                    try{
                        if(opens(staged,key)&&(!mainOk||!sha(staged).equals(sha(main)))){
                            if(!fresh.renameTo(path)){done.add("FAILED");return;}
                            done.add("PROMOTED_NEW");mainOk=true;
                        }else{if(!fresh.delete()){done.add("FAILED");return;}done.add("DROPPED_NEW");}
                    }finally{if(staged!=null)Arrays.fill(staged,(byte)0);}
                }
                if(backup.exists()){
                    if(mainOk){if(!backup.delete()){done.add("FAILED");return;}done.add("DROPPED_BAK");}
                    else{byte[] old=sealedBytes(backup);
                        try{if(opens(old,key)&&backup.renameTo(path))done.add("PROMOTED_BAK");else done.add("FAILED");}
                        finally{if(old!=null)Arrays.fill(old,(byte)0);}}
                }
            }finally{
                if(main!=null)Arrays.fill(main,(byte)0);
                synchronized(STORES){lastRecovery=String.join(":",done);RECOVERY_BY_NAME.put(storeName(path),lastRecovery);}
                android.util.Log.i(TAG,"recovery "+String.join(":",done));
            }
        }
        /** AtomicFile.openRead normalizes .bak/.new before our AEAD check. [recoverArtifacts] decides them at open; one that is
         * still there (recovery failed) or appears later holds the store for review; no reset or key creation. */
        InputStream readMainPreservingArtifacts()throws IOException{
            if(new File(path.getPath()+".bak").exists()||new File(path.getPath()+".new").exists()){
                held=true;throw error("TEXT_STORE_RECOVERY_REVIEW_REQUIRED");
            }
            return new FileInputStream(path);
        }
        synchronized <T>T transaction(Work<T> work){return transaction(work,result->true);}
        synchronized <T>T transaction(Work<T> work,CommitDecider<T> decider){
            requireReady();
            if(depth>0){depth++;try{T r=work.run();if(!decider.commit(r))rollbackOnly=true;return r;}catch(RuntimeException e){rollbackOnly=true;throw e;}finally{depth--;}}
            boolean outer=true;depth=1;rollbackOnly=false;pendingDone.clear();long t0=System.nanoTime();db.beginTransaction();
            byte[] plain=null,hash=null;boolean durable=false;long changesAfter=-1,schemaAfter=-1;
            try{
                T result=work.run();
                if(!decider.commit(result))return result;
                if(rollbackOnly)throw error("TEXT_STORE_TRANSACTION_ROLLED_BACK");
                // Nothing written since the memory DB last matched the sealed file (no row change, no schema change):
                // the whole-store snapshot is skipped (r8-1). Any change, even one rolled back, takes the snapshot as before.
                changesAfter=changes();schemaAfter=schemaVersion();
                boolean unchanged=changesAfter==sealedChanges&&schemaAfter==sealedSchema&&changesAfter>=0;
                if(outer&&!unchanged){long s0=System.nanoTime();plain=writeSnapshot();
                    try{hash=digest(plain);}catch(Exception e){throw error("TEXT_STORE_SNAPSHOT_FAILED");}
                    if(plain.length!=lastLength||!Arrays.equals(lastHash,hash)){
                    SecretKey key;try{key=existingKey();}catch(Exception e){verified=false;throw error("TEXT_STORE_KEY_UNAVAILABLE");}
                    if(key==null){verified=false;throw error("TEXT_STORE_KEY_UNAVAILABLE");}
                    try{persist(plain,key);}catch(CoreException e){if(e.code.startsWith("TEXT_STORE_KEY")||e.code.equals("TEXT_STORE_AUTHENTICATION_FAILED"))verified=false;throw e;}
                    durable=true;
                    }noteSeal(storeName(path),(System.nanoTime()-s0)/1_000_000L);}
                db.setTransactionSuccessful();if(outer&&plain!=null){lastHash=hash;lastLength=plain.length;sealedChanges=changesAfter;sealedSchema=schemaAfter;}
                done.addAll(pendingDone);return result;
            }catch(CoreException e){noteCapacity(e,path);throw e;}catch(RuntimeException e){if(durable)held=true;throw e;}
            finally{try{db.endTransaction();}catch(RuntimeException e){held=true;throw error("TEXT_STORE_COMMIT_REVIEW_REQUIRED");}finally{depth--;pendingDone.clear();if(plain!=null)Arrays.fill(plain,(byte)0);
                lastTransactionMs=(System.nanoTime()-t0)/1_000_000L;if(lastTransactionMs>=100)android.util.Log.i(TAG,"transaction ms="+lastTransactionMs);}}
        }
        byte[] unseal(byte[] encoded,SecretKey key){try{
            if(encoded.length<34||encoded[0]!=1)throw error("TEXT_STORE_FORMAT_REQUIRES_REVIEW");
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.DECRYPT_MODE,key,new GCMParameterSpec(128,encoded,1,12));cipher.updateAAD(aad);return cipher.doFinal(encoded,13,encoded.length-13);
        }catch(CoreException e){throw e;}catch(Exception e){throw error("TEXT_STORE_AUTHENTICATION_FAILED");}}
        void persist(byte[] plain,SecretKey key){byte[] ciphertext=null;FileOutputStream out=null;
            try{
                prove(key);
                if(cipherHash!=null){String current;try(InputStream in=readMainPreservingArtifacts()){current=shaOf(in,MAX_READ_BYTES+128);}
                    if(!cipherHash.equals(current)){held=true;throw error("TEXT_STORE_EXTERNAL_CHANGE_REQUIRES_REVIEW");}}
                Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.ENCRYPT_MODE,key);cipher.updateAAD(aad);
                if(cipher.getIV().length!=12)throw error("TEXT_STORE_NONCE_INVALID");ciphertext=cipher.doFinal(plain);
                out=atomic.startWrite();out.write(1);out.write(cipher.getIV());out.write(ciphertext);out.getFD().sync();
                atomic.finishWrite(out);out=null;
                byte[] head=new byte[13];head[0]=1;System.arraycopy(cipher.getIV(),0,head,1,12);
                String committed;try(InputStream in=readMainPreservingArtifacts()){committed=shaIfSame(in,head,ciphertext);}
                if(committed==null){held=true;throw error("TEXT_STORE_COMMIT_REVIEW_REQUIRED");}
                cipherHash=committed;
            }catch(Exception e){if(out!=null)atomic.failWrite(out);if(e instanceof CoreException)throw (CoreException)e;throw error("TEXT_STORE_COMMIT_FAILED");}
            finally{if(ciphertext!=null)Arrays.fill(ciphertext,(byte)0);}
        }
        void close(){if(keyProof!=null)Arrays.fill(keyProof,(byte)0);if(db!=null&&db.isOpen())db.close();try{if(lock!=null&&lock.isValid())lock.release();lockChannel.close();lockFile.close();}catch(Exception ignored){}}
    }
    /** v5.2 (DESIGN_V8 13): stores (by name) whose writes use format 2 (lean: no per-value wrapper, rowid as a plain number,
     * streamed). Empty (the default): every write is format 1. Restore reads both, always. [buildTag] names the build that
     * proved the lean round trip for a store (a small side file, no content), so the proof runs once per build and store. */
    private static volatile Set<String> leanStores=Collections.emptySet();
    /** The build named by [leanWrites] or [buildTag]; only those set it in the app. Package-visible for tests only (a test of
     * the empty build: no build known, a write over the line is refused); not for use outside tests. */
    static volatile String leanBuild="";
    public static void leanWrites(Set<String> names,String buildTag){
        if(names==null||buildTag==null||!buildTag.matches("[A-Za-z0-9_.-]{1,40}"))throw error("TEXT_STORE_FORMAT_INVALID");
        for(String n:names)name(n);leanStores=Collections.unmodifiableSet(new HashSet<>(names));leanBuild=buildTag;
    }
    /** v5.2 M1: names this build only ([leanWrites]'s stores are left as they are), for a process whose settings cannot be read:
     * P6 then knows the build. Null or empty: nothing. */
    public static void buildTag(String buildTag){
        if(buildTag==null||buildTag.isEmpty())return;
        if(!buildTag.matches("[A-Za-z0-9_.-]{1,40}"))throw error("TEXT_STORE_FORMAT_INVALID");
        leanBuild=buildTag;
    }
    /** Measurement only, per store name: format of the last sealed write in this process (0 before any), lean proofs passed,
     * lean proofs that did not match, lean proofs or lean snapshots that failed (an error, or a proof left half way by a
     * process that died: the store then writes format 1 in this process), the last proof's milliseconds (-1: none), the format
     * the store was read in when this process opened it (0: not opened), the plain bytes of the last seal or open (-1: none)
     * and the writes made in format 2 because format 1 was over the byte line (P6). */
    public static final class LeanStats{public volatile int last,opened,proved,mismatches,errors,forced;public volatile long proofMs=-1,plainBytes=-1;}
    /** v5.7, measurement only: how long each whole-store write took (snapshot, encryption and file; a first format-2 proof in it
     * too), per store name. A snapshot that came out as the file already is counts as well: it costs nearly the same. */
    private static final class Seals{long count;final ArrayDeque<long[]> kept=new ArrayDeque<>();}
    private static final Map<String,Seals> SEALS=new HashMap<>();
    private static final int SEALS_KEPT=4096;
    private static volatile long sealHeap=-1;
    /** v5.8, measurement only: the most Java heap in use right after a whole-store write in this process (what is not collected
     * yet counts too), or -1 before any. To be seen before a line is raised ([plainLimit]). */
    public static long sealHeapBytes(){return sealHeap;}
    private static void noteSeal(String name,long ms){Runtime rt=Runtime.getRuntime();sealHeap=Math.max(sealHeap,rt.totalMemory()-rt.freeMemory());synchronized(SEALS){Seals s=SEALS.computeIfAbsent(name,k->new Seals());s.count++;
        if(s.kept.size()>=SEALS_KEPT)s.kept.removeFirst();s.kept.addLast(new long[]{System.currentTimeMillis(),ms});}}
    /** Whole-store writes of [name] in this process so far. */
    public static long sealCount(String name){synchronized(SEALS){Seals s=SEALS.get(name);return s==null?0:s.count;}}
    /** The writes of [name] since the last call, oldest first: {wall time, milliseconds} each. */
    public static List<long[]> takeSeals(String name){synchronized(SEALS){Seals s=SEALS.get(name);if(s==null)return new ArrayList<>();
        List<long[]> r=new ArrayList<>(s.kept);s.kept.clear();return r;}}
    private static final Map<String,LeanStats> LEAN=new java.util.concurrent.ConcurrentHashMap<>();
    public static LeanStats leanStats(String name){return LEAN.computeIfAbsent(name,k->new LeanStats());}
    /** Proof tries per build before that build writes format 1 (design v5.2 P1: the first try and one more). */
    static final int PROOF_TRIES=2;
    /** A marker's tail for a round trip that did not match (P6): read as all tries used, and kept apart from "died twice". */
    static final String MISMATCH="mismatch";
    /** Tries already made by [build] from a marker's text ("build:tries", "build:mismatch": all); another build's marker or an
     * unreadable one: 0. */
    public static int proofTries(String marker,String build){
        int at=marker.lastIndexOf(':');if(at<=0||!marker.substring(0,at).equals(build))return 0;
        if(marker.substring(at+1).equals(MISMATCH))return PROOF_TRIES;
        try{return Math.max(0,Integer.parseInt(marker.substring(at+1)));}catch(NumberFormatException e){return 0;}
    }
    /** v5.2 (design v5.2 P4): the plain bytes the open store [name] would seal in format 1 now, counted from a format-1
     * snapshot that is wiped at once (nothing is written). Over the byte or row line in format 1: the store's line + 1 (the
     * line the judgement watches). -1 when the store is not open in this process, -2 when the snapshot fails otherwise.
     * For a once-a-day heartbeat number only: it costs one format-1 snapshot. */
    public static long formatOneBytes(String name){
        State s=null;synchronized(STORES){for(State x:STORES.values())if(storeName(x.path).equals(name)){s=x;break;}}
        if(s==null)return -1;
        synchronized(s){byte[] p=null;int line=s.line();try{if(s.held||!s.db.isOpen())return -1;p=snapshot(s.db,line);return p.length;}
            catch(CoreException e){CAPACITY_KIND.remove();return CAPACITY_CODE.equals(e.code)?line+1L:-2;}
            catch(Throwable e){CAPACITY_KIND.remove();return -2;}finally{if(p!=null)Arrays.fill(p,(byte)0);}}
    }
    /** Format 1, refused over [line] bytes. */
    private static byte[] snapshot(SQLiteDatabase db,int line){try{
        JSONArray objects=new JSONArray(),tables=new JSONArray();
        try(Cursor c=db.rawQuery("SELECT type,name,sql FROM sqlite_master WHERE sql IS NOT NULL AND name NOT LIKE 'sqlite_%' ORDER BY CASE type WHEN 'table' THEN 0 WHEN 'index' THEN 1 WHEN 'view' THEN 2 ELSE 3 END,name",null)){
            while(c.moveToNext())objects.put(new JSONObject().put("type",c.getString(0)).put("name",c.getString(1)).put("sql",c.getString(2)));
        }
        try(Cursor names=db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name!='sqlite_master' ORDER BY name",null)){
            int rows=0;while(names.moveToNext()){
                String table=names.getString(0);JSONArray columns=new JSONArray(),values=new JSONArray();
                // Do not ask CursorWindow to materialize an unbounded raw/body field first.
                StringBuilder sizeExpression=new StringBuilder("0");
                try(Cursor info=db.rawQuery("PRAGMA table_info("+quote(table)+")",null)){
                    while(info.moveToNext())sizeExpression.append("+coalesce(length(CAST(").append(quote(info.getString(info.getColumnIndexOrThrow("name")))).append(" AS BLOB)),0)");
                }
                try(Cursor size=db.rawQuery("SELECT max("+sizeExpression+") FROM "+quote(table),null)){
                    if(size.moveToFirst()&&!size.isNull(0)&&size.getLong(0)>MAX_ROW_BYTES)throw capacity(CAPACITY_ROW);
                }
                try(Cursor c=db.rawQuery("SELECT rowid AS __eum_rowid__,* FROM "+quote(table)+" ORDER BY rowid",null)){
                    for(String column:c.getColumnNames())columns.put(column);
                    while(c.moveToNext()){
                        if(++rows>100000)throw capacity(CAPACITY_TOTAL);JSONArray row=new JSONArray();
                        for(int i=0;i<c.getColumnCount();i++){
                            switch(c.getType(i)){
                                case Cursor.FIELD_TYPE_NULL:row.put(JSONObject.NULL);break;
                                case Cursor.FIELD_TYPE_INTEGER:row.put(new JSONObject().put("i",c.getLong(i)));break;
                                case Cursor.FIELD_TYPE_FLOAT:row.put(new JSONObject().put("f",c.getDouble(i)));break;
                                case Cursor.FIELD_TYPE_BLOB:row.put(new JSONObject().put("b",Base64.encodeToString(c.getBlob(i),Base64.NO_WRAP)));break;
                                default:row.put(new JSONObject().put("s",c.getString(i)));
                            }
                        }values.put(row);
                    }
                }tables.put(new JSONObject().put("name",table).put("columns",columns).put("rows",values));
            }
        }
        byte[] result=new JSONObject().put("format",1).put("objects",objects).put("tables",tables).toString().getBytes(StandardCharsets.UTF_8);
        if(result.length>line){Arrays.fill(result,(byte)0);CAPACITY_KIND.set(CAPACITY_TOTAL);throw new CoreException(CAPACITY_CODE,OVER_BYTES);}return result;
    }catch(CoreException e){throw e;}catch(Exception e){throw error("TEXT_STORE_SNAPSHOT_FAILED");}}
    /** The cause of a format-1 refusal for the byte line only (not the row lines), for P6. No stack, no content. */
    private static final Throwable OVER_BYTES=new Throwable("TOTAL_BYTES",null,false,false){};
    /** True when [lean] restored into a fresh memory database gives the same lean bytes again. Format 2 carries the SQLite
     * type of every value, so equal bytes mean equal schema, rows, rowids, types and values (the review 12/5 lowered the
     * peak: no format-1 snapshot is made). Throws what restore or the snapshot throws. */
    static boolean roundTrips(byte[] lean){
        String fake=roundTripForTest;if(fake!=null){if(fake.isEmpty())return false;throw error(fake);}
        SQLiteDatabase copy=null;byte[] again=null;
        try{copy=restoreCopy(lean);again=snapshotLean(copy,MAX_READ_BYTES,lean.length);return Arrays.equals(again,lean);}
        finally{if(again!=null)Arrays.fill(again,(byte)0);if(copy!=null)copy.close();}
    }
    /** For tests only, a test seam: nothing in the app sets it and nothing outside tests may. null, the default, is the real
     * round trip; "" makes it differ; any other text is thrown as that error code. */
    static volatile String roundTripForTest;
    /** [plain] (format 1 or 2) restored into a fresh memory database the caller closes. For the proof and the fixture test. */
    static SQLiteDatabase restoreCopy(byte[] plain){
        SQLiteDatabase copy=SQLiteDatabase.create(null);
        try{copy.execSQL("PRAGMA temp_store=MEMORY");restore(copy,plain);return copy;}catch(RuntimeException e){copy.close();throw e;}
    }
    /** A small side file's text (a build tag), or "" when missing or unreadable. */
    private static String readTag(File f){try{if(!f.isFile()||f.length()>64)return "";return new String(java.nio.file.Files.readAllBytes(f.toPath()),StandardCharsets.UTF_8).trim();}catch(Exception e){return "";}}
    private static void writeTag(File f,String tag){try{writeTagOrThrow(f,tag);}catch(Exception ignored){}}
    private static void writeTagOrThrow(File f,String tag)throws IOException{java.nio.file.Files.write(f.toPath(),tag.getBytes(StandardCharsets.UTF_8));}
    /** v5.2 format 2: the same objects and tables; a row is [rowid, values...] with an integer as a JSON number, text as a
     * JSON string, null as null, and only a float ({"f":x}) or a blob ({"b":base64}) wrapped. Streamed (no object per value)
     * and without org.json's escaping of '/'. Same row-size, row-count and size lines as format 1: refused over [line] bytes.
     * v5.8 [expect]: about how long it will be (the last one's length), so the buffer does not double past it (-1: not known). */
    private static byte[] snapshotLean(SQLiteDatabase db,int line,long expect){
        Buffer bytes=new Buffer((int)Math.max(1<<20,Math.min(expect+(1<<18),MAX_READ_BYTES)));
        try{
            // v5.7: buffered. JsonWriter hands on every quote, comma and value by itself, and a bare OutputStreamWriter ran its
            // encoder for each: millions of calls for a store of 30,000 rows (about 17 s a write on the phone, 12/22).
            android.util.JsonWriter w=new android.util.JsonWriter(new BufferedWriter(new OutputStreamWriter(bytes,StandardCharsets.UTF_8),1<<16));
            w.beginObject().name("format").value(2).name("objects").beginArray();
            try(Cursor c=db.rawQuery("SELECT type,name,sql FROM sqlite_master WHERE sql IS NOT NULL AND name NOT LIKE 'sqlite_%' ORDER BY CASE type WHEN 'table' THEN 0 WHEN 'index' THEN 1 WHEN 'view' THEN 2 ELSE 3 END,name",null)){
                while(c.moveToNext())w.beginObject().name("type").value(c.getString(0)).name("name").value(c.getString(1)).name("sql").value(c.getString(2)).endObject();
            }
            w.endArray().name("tables").beginArray();
            try(Cursor names=db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name!='sqlite_master' ORDER BY name",null)){
                int rows=0;while(names.moveToNext()){
                    String table=names.getString(0);
                    StringBuilder sizeExpression=new StringBuilder("0");
                    try(Cursor info=db.rawQuery("PRAGMA table_info("+quote(table)+")",null)){
                        while(info.moveToNext())sizeExpression.append("+coalesce(length(CAST(").append(quote(info.getString(info.getColumnIndexOrThrow("name")))).append(" AS BLOB)),0)");
                    }
                    try(Cursor size=db.rawQuery("SELECT max("+sizeExpression+") FROM "+quote(table),null)){
                        if(size.moveToFirst()&&!size.isNull(0)&&size.getLong(0)>MAX_ROW_BYTES)throw capacity(CAPACITY_ROW);
                    }
                    w.beginObject().name("name").value(table);
                    try(Cursor c=db.rawQuery("SELECT rowid AS __eum_rowid__,* FROM "+quote(table)+" ORDER BY rowid",null)){
                        w.name("columns").beginArray();for(String column:c.getColumnNames())w.value(column);w.endArray();
                        w.name("rows").beginArray();
                        while(c.moveToNext()){
                            if(++rows>100000)throw capacity(CAPACITY_TOTAL);w.beginArray();
                            for(int i=0;i<c.getColumnCount();i++){
                                switch(c.getType(i)){
                                    case Cursor.FIELD_TYPE_NULL:w.nullValue();break;
                                    case Cursor.FIELD_TYPE_INTEGER:w.value(c.getLong(i));break;
                                    case Cursor.FIELD_TYPE_FLOAT:w.beginObject().name("f").value(c.getDouble(i)).endObject();break;
                                    case Cursor.FIELD_TYPE_BLOB:w.beginObject().name("b").value(Base64.encodeToString(c.getBlob(i),Base64.NO_WRAP)).endObject();break;
                                    default:w.value(c.getString(i));
                                }
                            }w.endArray();
                            if(bytes.size()>line)throw capacity(CAPACITY_TOTAL);
                        }
                        w.endArray();
                    }
                    w.endObject();
                }
            }
            w.endArray().endObject();w.flush();
            byte[] result=bytes.toByteArray();
            if(result.length>line){Arrays.fill(result,(byte)0);throw capacity(CAPACITY_TOTAL);}return result;
        }catch(CoreException e){throw e;}catch(Exception e){throw error("TEXT_STORE_SNAPSHOT_FAILED");}
        finally{wipe(bytes);}
    }
    /** Best effort: the final buffer is zeroed in place (buffers left behind while it grew are not). */
    private static final class Buffer extends ByteArrayOutputStream{Buffer(int n){super(n);}void zero(){Arrays.fill(buf,(byte)0);count=0;}}
    private static void wipe(Buffer bytes){bytes.zero();}
    /** Returns the format read (1 or 2). */
    private static int restore(SQLiteDatabase db,byte[] plain){try{
        JSONObject root=new JSONObject(new String(plain,StandardCharsets.UTF_8));int format=root.getInt("format");if(format!=1&&format!=2)throw error("TEXT_STORE_FORMAT_REQUIRES_REVIEW");
        JSONArray objects=root.getJSONArray("objects"),tables=root.getJSONArray("tables");
        db.setForeignKeyConstraintsEnabled(false);db.beginTransaction();try{
            for(int i=0;i<objects.length();i++){JSONObject o=objects.getJSONObject(i);if(o.getString("type").equals("table")&&!o.getString("name").equals("android_metadata"))db.execSQL(o.getString("sql"));}
            for(int i=0;i<tables.length();i++){
                JSONObject t=tables.getJSONObject(i);String table=t.getString("name");JSONArray columns=t.getJSONArray("columns"),rows=t.getJSONArray("rows");
                if(table.equals("android_metadata")||table.equals("sqlite_sequence"))db.execSQL("DELETE FROM "+quote(table));
                StringBuilder col=new StringBuilder("rowid"),marks=new StringBuilder("?");for(int j=1;j<columns.length();j++){col.append(',').append(quote(columns.getString(j)));marks.append(",?");}
                String sql="INSERT INTO "+quote(table)+"("+col+") VALUES("+marks+")";
                for(int j=0;j<rows.length();j++){
                    JSONArray row=rows.getJSONArray(j);Object[] args=new Object[row.length()];
                    for(int k=0;k<args.length;k++){if(row.isNull(k))args[k]=null;
                        else if(format==2&&!(row.get(k) instanceof JSONObject)){Object v=row.get(k);
                            if(v instanceof String)args[k]=v;
                            else if(v instanceof Integer||v instanceof Long)args[k]=((Number)v).longValue();
                            else throw error("TEXT_STORE_FORMAT_REQUIRES_REVIEW");}
                        else{JSONObject v=row.getJSONObject(k);if(v.has("i"))args[k]=v.getLong("i");else if(v.has("f"))args[k]=v.getDouble("f");else if(v.has("b"))args[k]=Base64.decode(v.getString("b"),Base64.NO_WRAP);else args[k]=v.getString("s");}}
                    db.execSQL(sql,args);for(Object arg:args)if(arg instanceof byte[])Arrays.fill((byte[])arg,(byte)0);
                }
            }
            for(int i=0;i<objects.length();i++){JSONObject o=objects.getJSONObject(i);if(!o.getString("type").equals("table"))db.execSQL(o.getString("sql"));}
            try(Cursor c=db.rawQuery("PRAGMA foreign_key_check",null)){if(c.moveToFirst())throw error("TEXT_STORE_INTEGRITY_REQUIRES_REVIEW");}
            db.setTransactionSuccessful();
        }finally{db.endTransaction();db.setForeignKeyConstraintsEnabled(true);}
        return format;
    }catch(CoreException e){throw e;}catch(Exception e){throw error("TEXT_STORE_RESTORE_FAILED");}}
}
