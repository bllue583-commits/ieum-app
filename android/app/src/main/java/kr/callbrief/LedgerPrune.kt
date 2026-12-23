package kr.callbrief

import android.content.Context
import kr.co.callsummary.core.android.AndroidSqlPort
import kr.co.ieum.discovery.DiscoveryStateCodec
import java.io.File
import org.json.JSONObject
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Base64

/** v3.8 r18 (DESIGN_V7 4.1, r18-storage): removes the finished lines of the recording intake ledger that nothing reads again.
 *
 * What goes, and why it is safe (audit, code positions in DESIGN_V7 4.1 and the r18 report):
 *  - `discovery_intake_requests` rows of a **same-content look** (the stored file was read again and its hash had not
 *    changed: native receipt OBSERVE/SAME_CONTENT): the request is read only by [GeneralLocalStore.discoveryPlan] (the same
 *    operation id again, which only the queue row's `pending` carries) and by [GeneralLocalStore.recoverDiscoveryReceipt]
 *    (called with a `pending` id, or with a version's id by `localReceipt`). A same-content look adds no version, so after
 *    its `pending` is cleared no queue row names it. A row goes only when its native receipt and vault receipt are both
 *    there with the same request digest, the receipt is older than [KEEP_MS], no source version was made by it, no open
 *    vault intake has its id, and no queue row of any scope names it (pending, versions, audit notes).
 *  - `vault2_pending` rows with `completed=1`: [EncryptedRecordingStore.collect] looks for its committed vault receipt
 *    first and returns before it reads this row; [EncryptedRecordingStore.recoverPending] runs only for `completed=0`.
 *    Same age and receipt conditions; no queue row's pending (or audit note) names it.
 *
 *  - v5.1: the new-content request a stored version points at, [VERSION_KEEP_MS] (v5.6: 3 days with `db.requestKeepDays: 3`,
 *    after a copy of its own) after its receipt, when no pending, audit note or open vault intake names it.
 *  - v5.6 (design v5.7 R3, only with `db.retireDays` on, after a copy of its own): the finished queue rows of the selection in
 *    force from before the retirement cutoff, every row, header and policy row of older selections, and the document rows
 *    no remaining row names ([LedgerRetire]).
 *
 *  - the request of a recording given up ([OldIntakes]), once its open vault intake has ended and no queue row names it.
 *
 * Everything else stays (the immutable receipts, the vault receipts and references, the queue rows with work left or after
 * the cutoff, their documents). One transaction; running it again changes nothing. Before the first run that
 * deletes anything the sealed file is copied once ([copyFile]; given up after [COPY_GIVE_UP_MS] of failures) and the copy is deleted [COPY_KEEP_MS] after (it still
 * holds what was deleted, including private calls). The copy opens only from the original path (its key name and
 * associated data come from that path): see docs/OPERATIONS.md. */
internal object LedgerPrune {
    const val KEEP_MS=3L*86_400_000L
    const val COPY_KEEP_MS=7L*86_400_000L
    /** A safety copy that could not be made this long (phone storage full, say) no longer holds the prune back. */
    const val COPY_GIVE_UP_MS=3L*86_400_000L
    const val REQUESTS="discovery_intake_requests"
    /** v5.1 (DESIGN_V8 12, C): the request of a stored version (new content) goes this long after its receipt. */
    const val VERSION_KEEP_MS=14L*86_400_000L
    /** Heartbeat key (`dbPrune.deleted`) of the version requests, counted apart from the same-content ones. */
    const val VERSIONS="versionRequests"
    const val PENDING="vault2_pending"
    private const val STATE="ledger_prune_state"
    /** When the copy was made; -1: given up after [COPY_GIVE_UP_MS] of failures (the prune runs without one). */
    private const val COPY_MS="copy_ms"
    private const val COPY_FAIL_MS="copy_fail_ms"
    /** v5.1: the first run that deletes version requests makes a copy of its own (the r18 one-shot was used on the phone
     * 12/2 and is gone); -1: given up after [COPY_GIVE_UP_MS] of failures. */
    private const val COPY_V51_MS="copy_v51_ms"
    private const val COPY_V51_FAIL_MS="copy_v51_fail_ms"
    /** v5.6 (design v5.7 R6, 9-3; review 12/13 A, B): the first run with the retirement switched on, and the first with the
     * 3-day request keep, each make a copy first (one copy when both are new in the same run). No copy, no deletion of that
     * kind: it waits (never given up), the rest of the prune goes on; the wait shows as dbRetire.copyWaitMs. */
    private const val COPY_V57_RETIRE_MS="copy_v57_retire_ms"
    private const val COPY_V57_RETIRE_FAIL_MS="copy_v57_retire_fail_ms"
    private const val COPY_V57_KEEP_MS="copy_v57_keep_ms"
    private const val COPY_V57_KEEP_FAIL_MS="copy_v57_keep_fail_ms"
    /** v5.6: heartbeat keys (`dbPrune.deleted`) of the retirement, present only on a run with the switch on. */
    const val QUEUE_ROWS="queueRows"
    const val DOCUMENTS="documents"
    private const val CHUNK=400
    /** Skip codes (heartbeat dbPrune.skipped). */
    const val SKIP_IN_CALL="IN_CALL"
    const val SKIP_QUEUE_UNREADABLE="QUEUE_UNREADABLE"
    const val SKIP_COPY_FAILED="COPY_FAILED"
    const val SKIP_NO_LEDGER="NO_LEDGER"
    /** v5.7: the run ended in an exception (its transaction rolled back); after a colon the fixed failure code or the class name. */
    const val SKIP_ERROR="PRUNE_ERROR"
    fun failed(error:Throwable):Result = Result(emptyMap(),-1,-1,SKIP_ERROR+":"+AutomaticRecordingDiscovery.errorCode(error).removePrefix("ERROR:"),0,null)

    /** [deleted]: rows per table; [copyAtMs]: when the safety copy was made (null: none now); [copy]: "made" (this run),
     * "kept", "deleted" (after its 7 days), "none" (given up, the prune runs without one), null (no prune yet). */
    data class Result(val deleted:Map<String,Int>,val charsBefore:Long,val charsAfter:Long,val skipped:String?,val ms:Long,val copyAtMs:Long?,val copy:String?=null,
                      /** v5.6: the retirement counts of this run ([LedgerRetire.count], heartbeat dbRetire), null when not counted. */
                      val retire:org.json.JSONObject?=null,
                      /** v5.6: since when a v57 copy could not be made (the deletion it guards waits), null when none waits. */
                      val copyWaitMs:Long?=null,
                      /** v5.6: the store's characters right after the retirement's deletions, before the rest of the prune. */
                      val charsAfterRetire:Long?=null)
    const val COPY_MADE="made";const val COPY_KEPT="kept";const val COPY_DELETED="deleted";const val COPY_NONE="none"

    /** Deletes a safety copy older than [COPY_KEEP_MS] by its file time, whatever the store says (it holds the whole store as it
     * was). Run first in the daily work, before the store is opened. */
    fun dropOldCopy(context:Context,now:Long):Boolean { val f=copyFile(context);File(f.path+".tmp").delete()
        return f.isFile && f.lastModified()>0 && now-f.lastModified()>=COPY_KEEP_MS && f.delete() }

    fun copyFile(context:Context):File=File(File((context.applicationContext ?: context).noBackupFilesDir,"protected-databases-prune-copy-v1"),GeneralLocalStore.DATABASE+".sealed")

    private fun tables(port:AndroidSqlPort)=port.query("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'").map { it["name"].toString() }.toSet()

    /** Characters in the text and blob columns of every table (the measure of `dbTables.totalChars`). */
    fun totalChars(port:AndroidSqlPort):Long = tables(port).sumOf { t ->
        runCatching {
            val q="\""+t.replace("\"","\"\"")+"\""
            val cols=port.query("PRAGMA table_info($q)").filter { c -> val type=(c["type"]?.toString() ?: "").uppercase();type.isEmpty() || "TEXT" in type || "BLOB" in type || "CHAR" in type }
                .map { "coalesce(length(\""+it["name"].toString().replace("\"","\"\"")+"\"),0)" }
            if(cols.isEmpty()) 0L else (port.query("SELECT coalesce(sum(${cols.joinToString("+")}),0) AS c FROM $q").single()["c"] as? Number)?.toLong() ?: 0L
        }.getOrDefault(0L) }

    /** Operation ids any discovery queue row or header still names: pending, versions, and ids in audit notes. */
    /** [all]: pending, version and audit ids (a request a version points at is read by `localReceipt`); [open]: pending and
     * audit ids only (a vault intake row is read while its intake is open, never through a version). */
    private class Named(val all:Set<String>,val open:Set<String>)
    private fun referenced(port:AndroidSqlPort,names:Set<String>):Named? {
        val out=HashSet<String>();val open=HashSet<String>()
        fun add(text:String):Boolean {
            val state=try { DiscoveryStateCodec.decode(Base64.getDecoder().decode(text)) } catch(e:Exception) { return false }
            state.rows.values.forEach { r -> r.pending?.let { out+=it.operationId;open+=it.operationId };r.versions.forEach { v -> out+=v.operationId } }
            state.audit.forEach { a -> a.substringAfter(':',"").takeIf { it.isNotEmpty() }?.let { out+=it;open+=it } }
            return true
        }
        if("discovery_queue_rows" in names) for(row in port.query("SELECT payload FROM discovery_queue_rows")) if(!add(row["payload"].toString())) return null
        if("discovery_queue_roots" in names) for(row in port.query("SELECT header FROM discovery_queue_roots")) if(!add(row["header"].toString())) return null
        return Named(out,open)
    }

    private fun makeCopy(sealed:File,copy:File,now:Long):Boolean = runCatching {
        if(!sealed.isFile) return@runCatching false
        copy.parentFile?.mkdirs()
        val tmp=File(copy.path+".tmp");tmp.delete()
        FileInputStream(sealed).use { input -> FileOutputStream(tmp).use { out -> input.copyTo(out);out.flush();out.fd.sync() } }
        if(tmp.length()!=sealed.length() || !tmp.renameTo(copy)) { tmp.delete();return@runCatching false }
        copy.setLastModified(now);true
    }.getOrDefault(false)

    private fun state(port:AndroidSqlPort,key:String):Long? = (port.query("SELECT v FROM $STATE WHERE k=?",key).singleOrNull()?.get("v") as? Number)?.toLong()

    /** v5.1: the requests of stored versions whose receipt is from [before] or earlier (nothing open in the vault names them). */
    private fun versionRequests(port:AndroidSqlPort,names:Set<String>,owner:String,before:Long):List<String> = if(REQUESTS !in names) emptyList() else port.query("""SELECT d.operation_id AS id FROM $REQUESTS d
            JOIN vault2_intake_receipts v ON v.event_id=d.operation_id AND v.owner_key=d.owner_key AND v.request_digest=d.request_digest
            JOIN receipts r ON r.event_id=d.operation_id AND r.recording_id=v.recording_id AND r.source_version=v.source_version
            JOIN source_versions s ON s.observation_event_id=d.operation_id AND s.recording_id=v.recording_id AND s.source_version=v.source_version
            WHERE d.owner_key=? AND r.operation='OBSERVE' AND r.outcome='NEW_CONTENT_VERSION' AND r.created_at_ms<=?
            ${if(PENDING in names) "AND NOT EXISTS(SELECT 1 FROM $PENDING p WHERE p.event_id=d.operation_id AND p.completed=0)" else ""}""",owner,before)
            .map { it["id"].toString() }

    /** [busy]: a skip code decided outside (a call now), or null. [retire] (v5.6): the retirement switches and the selection
     * in force; the counts run first, before every skip and the early return (design v5.7 9-2 #2), and only read. */
    fun run(port:AndroidSqlPort,owner:String,now:Long,sealed:File,copy:File,busy:String?,retire:LedgerRetire.Retire=LedgerRetire.Retire.OFF):Result = port.transaction {
        // During a call nothing is read either (review 12/13 F): the run is retried an hour on, the counts with it.
        if(busy!=null) return@transaction prune(port,owner,now,sealed,copy,busy,retire,null).copy(retire=JSONObject().put("skipped",busy))
        val t0=System.nanoTime()
        val names=tables(port)
        // The queue decoded once (F) for the counts, the plan and the ids the prune keeps.
        val q=runCatching { LedgerRetire.queue(port,names) }.getOrNull()
        val counted=q?.let { runCatching {
            val req3=runCatching { LedgerRetire.named(q)?.let { n -> versionRequests(port,names,owner,now-3*86_400_000L).count { it !in n.second } } }.getOrNull()
            LedgerRetire.count(port,names,q,now,retire,req3) }.getOrNull() }
        val countMs=(System.nanoTime()-t0)/1_000_000L
        val r=prune(port,owner,now,sealed,copy,busy,retire,q)
        counted?.put("ms",countMs)?.put("storedCutoffMs",runCatching { maxOf(kr.callbrief.pipeline.FirstPass.FROM_MS,LedgerRetire.storedCutoff(port)) }.getOrNull() ?: JSONObject.NULL)
            ?.put("copyWaitMs",r.copyWaitMs ?: JSONObject.NULL)?.put("charsAfterRetire",r.charsAfterRetire ?: JSONObject.NULL)
        r.copy(retire=counted)
    }

    private fun prune(port:AndroidSqlPort,owner:String,now:Long,sealed:File,copy:File,busy:String?,retire:LedgerRetire.Retire,q:LedgerRetire.Queue?):Result = port.transaction {
        val t0=System.nanoTime()
        fun ms()=(System.nanoTime()-t0)/1_000_000L
        // No change of rows or schema when it is there already: an unchanged transaction does not rewrite the file.
        port.execute("CREATE TABLE IF NOT EXISTS $STATE(k TEXT PRIMARY KEY,v INTEGER NOT NULL)")
        // The safety copy: kept COPY_KEEP_MS after it was made, then deleted, also on a day the prune itself is skipped.
        var copyAt=state(port,COPY_MS)
        if(copy.isFile && copyAt==null) { copyAt=copy.lastModified().takeIf { it>0 } ?: now;port.execute("INSERT OR REPLACE INTO $STATE VALUES(?,?)",COPY_MS,copyAt) }
        if(copy.isFile && copyAt!=null && copyAt>0 && now-copyAt>=COPY_KEEP_MS) copy.delete()
        File(copy.path+".tmp").delete()
        val kept=if(copy.isFile) copyAt else null
        val copyState=when { copyAt==-1L -> COPY_NONE;copy.isFile -> COPY_KEPT;copyAt!=null -> COPY_DELETED;else -> null }
        val names=tables(port)
        var skipDeleted=emptyMap<String,Int>();var skipCopyAt=kept;var skipCopy=copyState;var skipWait:Long?=null;var skipAfter:Long?=null
        fun skip(code:String)=Result(skipDeleted,-1,-1,code,ms(),skipCopyAt,skipCopy,copyWaitMs=skipWait,charsAfterRetire=skipAfter)
        if(busy!=null) return@transaction skip(busy)
        // No skip while a transcription runs: every write of the store is one transaction under the same lock
        // (ProtectedDatabase.State.transaction is synchronized) and no transcription code reads or writes these two tables.
        if(listOf("vault2_intake_receipts","receipts","source_versions").any { it !in names } || (REQUESTS !in names && PENDING !in names)) return@transaction skip(SKIP_NO_LEDGER)
        // v5.6 (design v5.7 R3-R6, 9-3): with a switch on, the retirement first, so the requests only the retired rows named
        // go below in the same run. With both switches as they were (0, 14) nothing here runs, reads or writes.
        val wantRetire=retire.on;val wantKeep=retire.keepDays<DbRetire.KEEP_DEFAULT
        var retireOk=wantRetire && state(port,COPY_V57_RETIRE_MS)!=null
        var keepOk=wantKeep && state(port,COPY_V57_KEEP_MS)!=null
        var madeV57=false;var waitSince:Long?=null
        val need=listOfNotNull(if(wantRetire && !retireOk) COPY_V57_RETIRE_MS to COPY_V57_RETIRE_FAIL_MS else null,
            if(wantKeep && !keepOk) COPY_V57_KEEP_MS to COPY_V57_KEEP_FAIL_MS else null)
        if(need.isNotEmpty()) {
            if(makeCopy(sealed,copy,now)) {
                need.forEach { (made,_) -> port.execute("INSERT OR REPLACE INTO $STATE VALUES(?,?)",made,now) }
                port.execute("INSERT OR REPLACE INTO $STATE VALUES(?,?)",COPY_MS,now)
                retireOk=wantRetire;keepOk=wantKeep;madeV57=true
                skipCopyAt=now;skipCopy=COPY_MADE
            } else waitSince=need.minOf { (_,fail) -> state(port,fail) ?: now.also { port.execute("INSERT OR REPLACE INTO $STATE VALUES(?,?)",fail,it) } }
        }
        skipWait=waitSince
        var retiredRows=0;var retiredDocs=0;var goneRows=emptySet<Pair<String,String>>();var goneScopes=emptySet<String>()
        // The measure before anything of this run goes (a whole-store read: only when the retirement runs).
        val charsAtStart=if(retireOk) totalChars(port) else null
        var charsAfterRetire:Long?=null
        if(retireOk) {
            val queue=q ?: LedgerRetire.queue(port,names)
            // v5.7: never past the newest recording less the days; with no recording time nothing is raised.
            val cut=LedgerRetire.cutoffInForce(port,queue,now,retire).also { if(it>0) LedgerRetire.raiseCutoff(port,it) }
            LedgerRetire.plan(port,names,queue,retire,cut)?.let { p ->
                p.rows.forEach { r -> port.execute("DELETE FROM ${LedgerRetire.ROWS} WHERE scope=? AND document_id=?",r.scope,r.documentId) }
                retiredRows=p.rows.size;goneRows=p.rows.map { it.scope to it.documentId }.toSet();goneScopes=p.oldScopes
                p.oldScopes.chunked(CHUNK).forEach { c -> val marks=c.joinToString(",") { "?" }
                    if(LedgerRetire.ROOTS in names) port.execute("DELETE FROM ${LedgerRetire.ROOTS} WHERE scope IN ($marks)",*c.toTypedArray())
                    if(LedgerRetire.POLICY in names) port.execute("DELETE FROM ${LedgerRetire.POLICY} WHERE scope IN ($marks)",*c.toTypedArray()) }
                p.docs.forEach { (root,id) -> port.execute("DELETE FROM ${LedgerRetire.DOCS} WHERE root=? AND document_id=?",root,id) }
                retiredDocs=p.docs.size
            }
            charsAfterRetire=totalChars(port)
        }
        skipAfter=charsAfterRetire
        val retireDeleted=if(retire.on) mapOf(QUEUE_ROWS to retiredRows,DOCUMENTS to retiredDocs) else emptyMap()
        skipDeleted=retireDeleted
        val versionKeepMs=if(keepOk) retire.keepDays*86_400_000L else VERSION_KEEP_MS
        val named=(if(q!=null) LedgerRetire.named(q,goneRows,goneScopes)?.let { Named(it.first,it.second) } else referenced(port,names))
            ?: return@transaction skip(SKIP_QUEUE_UNREADABLE)
        val cutoff=now-KEEP_MS
        val requests=if(REQUESTS !in names) emptyList() else port.query("""SELECT d.operation_id AS id FROM $REQUESTS d
            JOIN vault2_intake_receipts v ON v.event_id=d.operation_id AND v.owner_key=d.owner_key AND v.request_digest=d.request_digest
            JOIN receipts r ON r.event_id=d.operation_id AND r.recording_id=v.recording_id AND r.source_version=v.source_version
            WHERE d.owner_key=? AND r.operation='OBSERVE' AND r.outcome='SAME_CONTENT' AND r.created_at_ms<=?
            AND NOT EXISTS(SELECT 1 FROM source_versions s WHERE s.observation_event_id=d.operation_id)
            ${if(PENDING in names) "AND NOT EXISTS(SELECT 1 FROM $PENDING p WHERE p.event_id=d.operation_id AND p.completed=0)" else ""}""",owner,cutoff)
            .map { it["id"].toString() }.filter { it !in named.all }+
            // The request of a recording given up, once its intake ended with its sealed copy ([OldIntakes]).
            (if(REQUESTS !in names || PENDING !in names || OldIntakes.TABLE !in names) emptyList() else port.query("""SELECT d.operation_id AS id FROM $REQUESTS d
                JOIN ${OldIntakes.TABLE} g ON g.event_id=d.operation_id
                WHERE d.owner_key=? AND NOT EXISTS(SELECT 1 FROM $PENDING p WHERE p.event_id=d.operation_id)
                AND NOT EXISTS(SELECT 1 FROM receipts r WHERE r.event_id=d.operation_id)""",owner)
                .map { it["id"].toString() }.filter { it !in named.all })
        val pending=if(PENDING !in names) emptyList() else port.query("""SELECT p.event_id AS id FROM $PENDING p
            JOIN vault2_intake_receipts v ON v.event_id=p.event_id AND v.owner_key=p.owner_key AND v.request_digest=p.request_digest
            JOIN receipts r ON r.event_id=p.event_id AND r.recording_id=v.recording_id AND r.source_version=v.source_version
            WHERE p.owner_key=? AND p.completed=1 AND r.created_at_ms<=?""",owner,cutoff)
            .map { it["id"].toString() }.filter { it !in named.open }
        // v5.1 (DESIGN_V8 12, C): the request a stored version points at. In the app only a queue row's pending id is ever
        // read back (discoveryPlan, recoverDiscoveryReceipt through Sink.recover); RecordingDiscovery.localReceipt and
        // recoverLocalReceipt read version ids but have no caller outside tests, and throw RECEIPT_BINDING_MISMATCH for
        // such a version afterwards. Kept: anything a pending, an audit note or an open vault intake names, and the
        // last [VERSION_KEEP_MS] (the original audio itself goes 14 days after its transcript).
        var versions=versionRequests(port,names,owner,now-versionKeepMs).filter { it !in named.open && it !in requests }
        if(requests.isEmpty() && pending.isEmpty() && versions.isEmpty()) return@transaction totalChars(port).let { c -> Result(mapOf(REQUESTS to 0,PENDING to 0,VERSIONS to 0)+retireDeleted,charsAtStart ?: c,c,null,ms(),if(madeV57) now else kept,if(madeV57) COPY_MADE else copyState,copyWaitMs=waitSince,charsAfterRetire=charsAfterRetire) }
        // The first run that deletes anything copies the sealed file as it is now (nothing of this transaction is in it yet).
        var madeAt=if(madeV57) now else kept;var copyNow=if(madeV57) COPY_MADE else copyState
        if(state(port,COPY_MS)==null) {
            if(makeCopy(sealed,copy,now)) { port.execute("INSERT OR REPLACE INTO $STATE VALUES(?,?)",COPY_MS,now);madeAt=now;copyNow=COPY_MADE }
            else {
                // A copy that keeps failing (the phone's storage is full, say) must not keep the store on its way to 100%.
                val since=state(port,COPY_FAIL_MS) ?: now.also { port.execute("INSERT OR REPLACE INTO $STATE VALUES(?,?)",COPY_FAIL_MS,it) }
                if(now-since<COPY_GIVE_UP_MS) return@transaction skip(SKIP_COPY_FAILED)
                port.execute("INSERT OR REPLACE INTO $STATE VALUES(?,?)",COPY_MS,-1L);madeAt=null;copyNow=COPY_NONE
            }
        }
        // v5.1: before the first deletion of version requests, a fresh copy (also when the r18 copy was made today).
        if(versions.isNotEmpty() && state(port,COPY_V51_MS)==null) {
            if(copyNow==COPY_MADE || makeCopy(sealed,copy,now)) {
                port.execute("INSERT OR REPLACE INTO $STATE VALUES(?,?)",COPY_V51_MS,now);port.execute("INSERT OR REPLACE INTO $STATE VALUES(?,?)",COPY_MS,now)
                madeAt=now;copyNow=COPY_MADE
            } else {
                val since=state(port,COPY_V51_FAIL_MS) ?: now.also { port.execute("INSERT OR REPLACE INTO $STATE VALUES(?,?)",COPY_V51_FAIL_MS,it) }
                // No copy yet: the version requests wait (the rest of the prune goes on); given up after COPY_GIVE_UP_MS.
                if(now-since<COPY_GIVE_UP_MS) versions=emptyList()
                else port.execute("INSERT OR REPLACE INTO $STATE VALUES(?,?)",COPY_V51_MS,-1L)
            }
        }
        val before=charsAtStart ?: totalChars(port)
        val gone=requests+versions
        if(gone.isNotEmpty()) {
            // The request rows are guarded against delete; the guard goes for these rows only and comes back in this transaction.
            val guard=port.query("SELECT sql FROM sqlite_master WHERE type='trigger' AND name='discovery_request_delete'").singleOrNull()?.get("sql")?.toString()
            if(guard!=null) port.execute("DROP TRIGGER discovery_request_delete")
            gone.chunked(CHUNK).forEach { c -> port.execute("DELETE FROM $REQUESTS WHERE owner_key=? AND operation_id IN (${c.joinToString(",") { "?" }})",owner,*c.toTypedArray()) }
            if(guard!=null) port.execute(guard)
        }
        pending.chunked(CHUNK).forEach { c -> port.execute("DELETE FROM $PENDING WHERE owner_key=? AND completed=1 AND event_id IN (${c.joinToString(",") { "?" }})",owner,*c.toTypedArray()) }
        Result(mapOf(REQUESTS to requests.size,PENDING to pending.size,VERSIONS to versions.size)+retireDeleted,before,totalChars(port),null,ms(),madeAt,copyNow,copyWaitMs=waitSince,charsAfterRetire=charsAfterRetire)
    }
}
