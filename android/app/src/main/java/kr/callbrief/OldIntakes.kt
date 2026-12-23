package kr.callbrief

import kr.co.callsummary.core.JsonCanonical
import kr.co.callsummary.core.SqlCallRepository
import kr.co.callsummary.core.android.AndroidSqlPort
import kr.co.callsummary.core.android.JsonBridge
import kr.co.callsummary.vault.EncryptedAudioVault

/** Recordings given up: their intake was cut off, the board moved on, and they are older than
 * [EncryptedRecordingStore.RESUME_MS], so [EncryptedRecordingStore] refuses them for good (INTAKE_REVISION_CONFLICT) while the
 * discovery kept trying them.
 *
 * [TABLE] is the one record of it. The discovery's policy excludes a file named there ([keys], [NativeDiscoverySession]), so
 * no change of settings or of the file brings it back (the same audio as another document, in another folder say, is another
 * recording), and no new state goes into the queue (a build that does not
 * know a state cannot read the queue at all). An intake already running when the row is written ends in the attach ([has]).
 *
 * The recording in the phone's folder is never touched. The sealed copy in the vault goes only on positive evidence:
 * the open intake of a recording given up in an earlier run notes the file, no reference names it, and the original is read in
 * the folder right before with the same bytes ([originalIsThere]). Otherwise the copy stays ([Result.held]): it may be the only
 * one. A file nobody noted is only counted ([Result.other]). */
internal object OldIntakes {
    const val TABLE="vault_given_up"
    /** Sealed copies deleted in one run at most (the daily run; an update and a skipped prune add runs). */
    const val DROP_A_RUN=30
    /** More than this many at once is no backlog but a mistake: nothing is given up, the count is shown ([Result.fuse]). */
    const val FUSE=200

    /** One run. [givenUp]: all so far; [fresh]: in this run; [fuse]: how many were not given up because of [FUSE]; [dropped]
     * and [failed]: sealed copies deleted and not deletable now; [held]: left because the original was not confirmed;
     * what is left of the loose files: [waiting] (noted by an intake given up), [open] (noted by another open intake), [other]
     * (noted by none). */
    data class Result(val givenUp:Int,val fresh:Int,val fuse:Int,val dropped:Int,val failed:Int,val held:Int,val waiting:Int,val open:Int,val other:Int)

    /** The key of one file of one folder: a digest, so no name is kept. */
    fun key(root:String,document:String):String=JsonCanonical.digest(SqlCallRepository.map("root",root,"document",document))
    private fun exists(port:AndroidSqlPort,table:String=TABLE)=port.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",table).isNotEmpty()
    fun keys(port:AndroidSqlPort):Set<String> =
        if(!exists(port)) emptySet() else port.query("SELECT document_key FROM $TABLE").map { it["document_key"].toString() }.toSet()
    fun has(port:kr.co.callsummary.core.SqlPort,recording:String):Boolean =
        port.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",TABLE).isNotEmpty() &&
            port.query("SELECT 1 FROM $TABLE WHERE recording_id=? LIMIT 1",recording).isNotEmpty()

    /** An intake the vault's ledger still has open, with the folder and file it came from. */
    class Open(val row:Map<String,Any?>,val metadata:Map<String,Any?>) {
        val event=row["event_id"].toString();val recording=metadata["recording_id"].toString()
        val file=row["ciphertext_sha256"]?.toString();val root=row["root"].toString();val document=row["document_id"].toString()
        /** As [EncryptedRecordingStore] takes it: the filename time first, else the modified time; 0: not known. */
        val recordedMs=DiscoveryCutoff.startedAtMs(metadata["display_name"]?.toString().orEmpty()) ?: (metadata["modified_at_ms"] as? Number)?.toLong() ?: 0L
    }
    fun open(port:AndroidSqlPort,owner:String):List<Open> = if(!exists(port,LedgerPrune.REQUESTS)) emptyList() else
        port.query("""SELECT p.*,d.root,d.document_id FROM vault2_pending p JOIN ${LedgerPrune.REQUESTS} d ON d.operation_id=p.event_id AND d.owner_key=p.owner_key
            WHERE p.owner_key=? AND p.completed=0 ORDER BY p.event_id""",owner).map { Open(it,JsonBridge.parseObject(it["metadata_json"].toString())) }

    /** How many stored calls from the newest one the age is counted from: up to four recorded under a wrong clock do not count. */
    private const val FROM_NEWEST=5
    /** Records what is given up; ([Result.fresh], [Result.fuse]). [refused]: the attach would refuse this intake now, whatever
     * is tried; a file goes only when that holds for every intake it has open. The age is counted from the newest calls stored
     * ([FROM_NEWEST]) when that is earlier than [now]: a phone clock that ran ahead gives nothing up. */
    fun giveUp(port:AndroidSqlPort,owner:String,now:Long,refused:(Open)->Boolean):Pair<Int,Int> = port.transaction {
        val newest=(port.query("SELECT filename_time_candidate_ms AS m FROM local_files WHERE filename_time_candidate_ms IS NOT NULL ORDER BY m DESC LIMIT ?",FROM_NEWEST.toLong())
            .lastOrNull()?.get("m") as? Number)?.toLong() ?: return@transaction 0 to 0
        val at=minOf(now,newest);val known=keys(port)
        val due=open(port,owner).groupBy { key(it.root,it.document) }.filterKeys { it !in known }.values.filter { all -> all.all { o ->
            o.recordedMs>0 && at-o.recordedMs>EncryptedRecordingStore.RESUME_MS &&
                port.query("SELECT 1 FROM recordings WHERE recording_id=?",o.recording).isEmpty() && refused(o) } }.map { it.first() }
        if(due.isEmpty()) return@transaction 0 to 0
        if(due.size>FUSE) return@transaction 0 to due.size
        port.execute("CREATE TABLE IF NOT EXISTS $TABLE(document_key TEXT PRIMARY KEY,recording_id TEXT NOT NULL,event_id TEXT NOT NULL,recorded_ms INTEGER NOT NULL,at_ms INTEGER NOT NULL)")
        due.forEach { port.execute("INSERT INTO $TABLE VALUES(?,?,?,?,?)",key(it.root,it.document),it.recording,it.event,it.recordedMs,now) }
        due.size to 0
    }

    /** The open intakes of the files given up in an earlier run ([before]: [keys] as that run left them), without any whose noted
     * file a reference names. */
    fun ended(port:AndroidSqlPort,owner:String,before:Set<String>):List<Open> = if(before.isEmpty()) emptyList() else port.transaction {
        val named=refs(port)
        open(port,owner).filter { key(it.root,it.document) in before && it.file !in named }
    }
    /** True only when the original is in the selected folder now and is the very recording that was sealed: it is found by its
     * document, its size is the intake's, and its bytes, read once through, have the intake's hash. Anything else (no folder
     * access or consent, a file gone, changed or of an excluded contact, any error) is false. Holds no lock of the store or
     * the vault while it reads. */
    fun originalIsThere(source:SelectedRecordingSource?,o:Open,check:()->Unit):Boolean {
        if(source==null || source.rootUri!=o.root) return false
        val bytes=(o.row["plaintext_bytes"] as? Number)?.toLong() ?: return false
        return runCatching {
            source.checkSelected();if(!source.collectionAccepted) return@runCatching false
            val uri=android.provider.DocumentsContract.buildDocumentUriUsingTree(android.net.Uri.parse(o.root),o.document).toString()
            val d=source.stat(SourceDocument(o.document,uri,"",-1,"",-1))
            if(d.documentId!=o.document || d.size!=bytes || d.partial) return@runCatching false
            val hash=java.security.MessageDigest.getInstance("SHA-256");val part=ByteArray(65_536);var n=0L
            source.open(d).use { input -> while(true) { check();val r=input.read(part);if(r<0) break;n+=r;if(n>bytes) return@runCatching false;hash.update(part,0,r) } }
            n==bytes && EncryptedAudioVault.hex(hash.digest())==o.row["plaintext_sha256"]
        }.getOrDefault(false)
    }
    fun refs(port:AndroidSqlPort):Set<String> = port.query("SELECT ciphertext_sha256 FROM vault2_refs").map { it["ciphertext_sha256"].toString() }.toSet()
    /** Ends the intakes whose sealed copy is gone. */
    fun end(port:AndroidSqlPort,owner:String,gone:List<Open>) { if(gone.isNotEmpty()) port.transaction {
        gone.forEach { port.execute("DELETE FROM vault2_pending WHERE event_id=? AND owner_key=? AND completed=0",it.event,owner) };null } }
}
