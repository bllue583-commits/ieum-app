package kr.callbrief

import kr.co.callsummary.core.android.AndroidSqlPort
import kr.co.ieum.discovery.DiscoveryStateCodec
import kr.co.ieum.discovery.DiscoveryTypes.Row
import kr.co.ieum.discovery.DiscoveryTypes.Status
import org.json.JSONObject
import java.util.Base64

/** v5.6 (design v5.7, 9절 first): the old-record retirement of the discovery queue's rows and the discovery documents.
 *
 * A queue row (`discovery_queue_rows`: scope, document id, payload) holds the whole state of one file of the folder in an
 * encoded payload; nothing about it can be asked in SQL, so it is decoded and judged here, and deleted by its key (R3). A
 * row of the selection in force (its [Retire.scope]) retires when its file is from before the cutoff (the filename time
 * first, else the modified time, as [DiscoveryCutoff]), nothing is open on it (no pending) and its state is finished
 * ([FINISHED]). A row of another selection (an older revision or another folder) is read by no code (R3b, PR #24) and
 * retires whatever its age. The counts ([count]) run every day, in the prune's transaction, before any of its skips (9-2 #2). */
internal object LedgerRetire {
    /** The switches in force and the selection the discovery uses now ([scope]: the queue's scope digest, [tree]: the folder). */
    data class Retire(val days:Int=0,val keepDays:Int=DbRetire.KEEP_DEFAULT,val scope:String?=null,val tree:String?=null) {
        val on get()=days>0
        companion object { val OFF=Retire() }
    }
    const val DAY_MS=86_400_000L
    /** The prune's state table ([LedgerPrune]) and the key of the retirement cutoff in it (R1: in the store itself, so the
     * discovery reads it inside its own transactions, R2). */
    const val STATE="ledger_prune_state"
    const val CUTOFF_KEY="retire_cutoff_ms"

    /** The stored retirement cutoff, 0 when there is none (no table, no row): the discovery then keeps its own (10/1, 9-2 #6). */
    fun storedCutoff(port:AndroidSqlPort):Long {
        if(port.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",STATE).isEmpty()) return 0L
        return (port.query("SELECT v FROM $STATE WHERE k=?",CUTOFF_KEY).singleOrNull()?.get("v") as? Number)?.toLong() ?: 0L
    }
    /** Raises the stored cutoff to [to]; never lowers it (R5). Returns the cutoff in force afterwards. Inside the prune's
     * transaction (its state table is there). */
    fun raiseCutoff(port:AndroidSqlPort,to:Long):Long {
        val now=storedCutoff(port)
        if(to<=now) return now
        port.execute("INSERT OR REPLACE INTO $STATE VALUES(?,?)",CUTOFF_KEY,to)
        return to
    }
    val AGES=listOf(30,45,60,90)
    /** States in which nothing more happens to a file until its folder changes. */
    val FINISHED=setOf(Status.STORED,Status.UNCHANGED,Status.HELD_EXCLUDED,Status.HELD_UNCONFIRMED,Status.HELD_UNSUPPORTED,Status.MISSING_ALIAS)
    const val ROWS="discovery_queue_rows"
    const val ROOTS="discovery_queue_roots"
    const val POLICY="discovery_policy_revisions"
    const val DOCS="discovery_documents"

    /** 00:00 KST of [now]'s day, less [days], never before the first pass's 10/1 ([kr.callbrief.pipeline.FirstPass.FROM_MS]). */
    fun cutoffFor(now:Long,days:Int):Long {
        val midnight=java.time.Instant.ofEpochMilli(now).atZone(kr.callbrief.pipeline.CallRecordStore.KST).toLocalDate()
            .atStartOfDay(kr.callbrief.pipeline.CallRecordStore.KST).toInstant().toEpochMilli()
        return maxOf(kr.callbrief.pipeline.FirstPass.FROM_MS,midnight-days*DAY_MS)
    }

    class QueueRow(val scope:String,val documentId:String,val chars:Int,val row:Row?)
    /** Every queue row, decoded (a row that does not decode is kept, [QueueRow.row] null). */
    fun queueRows(port:AndroidSqlPort):List<QueueRow> = port.query("SELECT scope,document_id,payload FROM $ROWS").map { r ->
        val text=r["payload"].toString()
        val row=runCatching { DiscoveryStateCodec.decode(Base64.getDecoder().decode(text)).rows.values.single() }.getOrNull()
        QueueRow(r["scope"].toString(),r["document_id"].toString(),text.length,row)
    }
    fun before(row:Row,cutoff:Long):Boolean = row.metadata!=null && DiscoveryCutoff.before(row.metadata.displayName ?: "",row.metadata.modifiedMs ?: 0L,cutoff)
    fun finished(row:Row):Boolean = row.pending==null && row.status in FINISHED
    /** A row of the selection in force that retires at [cutoff]. */
    fun retires(q:QueueRow,cutoff:Long):Boolean = q.row!=null && before(q.row,cutoff) && finished(q.row)
    /** Operation ids a row or header names (pending, versions, audit notes). */
    private fun named(text:String):Set<String> = runCatching {
        val s=DiscoveryStateCodec.decode(Base64.getDecoder().decode(text));val out=HashSet<String>()
        s.rows.values.forEach { r -> r.pending?.let { out+=it.operationId };r.versions.forEach { v -> out+=v.operationId } }
        s.audit.forEach { a -> a.substringAfter(':',"").takeIf { it.isNotEmpty() }?.let { out+=it } };out }.getOrDefault(emptySet())

    /** The plan at [cutoff]: the queue rows ([rows], by key), the old selections' headers and policy rows ([oldScopes]) and the
     * document rows ([docs], by root and document id) that go, with the counts of [count]. */
    class Plan(val rows:List<QueueRow>,val oldScopes:Set<String>,val docs:List<Pair<String,String>>,val docChars:Long,val headerChars:Long,
               val held:Int,val all:List<QueueRow>,val roots:Map<String,Int>)
    fun plan(port:AndroidSqlPort,names:Set<String>,retire:Retire,cutoff:Long):Plan? {
        if(retire.scope==null || ROWS !in names) return null
        val all=queueRows(port)
        val roots=if(ROOTS in names) port.query("SELECT scope,length(header) AS n FROM $ROOTS").associate { it["scope"].toString() to ((it["n"] as? Number)?.toInt() ?: 0) } else emptyMap()
        val gone=ArrayList<QueueRow>();var held=0
        for(q in all) {
            if(q.scope!=retire.scope) { gone+=q;continue }
            val r=q.row ?: continue
            if(!before(r,cutoff)) continue
            if(finished(r)) gone+=q else held++
        }
        val oldScopes=(all.map { it.scope }+roots.keys).filter { it!=retire.scope }.toSet()
        // A document row stays while a row of the selection in force still names its file (the discovery reads its uri).
        val docs=ArrayList<Pair<String,String>>();var docChars=0L
        if(DOCS in names) {
            val goneKeys=gone.filter { it.scope==retire.scope }.map { it.documentId }.toSet()
            val kept=all.filter { it.scope==retire.scope && it.documentId !in goneKeys }.map { it.documentId }.toSet()
            for(d in port.query("SELECT root,document_id,name,modified,length(root)+length(document_id)+length(uri)+length(name)+length(mime) AS n FROM $DOCS")) {
                val root=d["root"].toString();val id=d["document_id"].toString()
                val old=root!=retire.tree || (id !in kept && DiscoveryCutoff.before(d["name"]?.toString().orEmpty(),(d["modified"] as? Number)?.toLong() ?: 0L,cutoff))
                if(old) { docs+=root to id;docChars+=(d["n"] as? Number)?.toLong() ?: 0L }
            }
        }
        val headerChars=roots.filterKeys { it in oldScopes }.values.sumOf { it.toLong() }
        return Plan(gone,oldScopes,docs,docChars,headerChars,held,all,roots)
    }

    /** Heartbeat `dbRetire` (9-2 #3): {days, cutoffMs, scopes, bySelection{current,old}, byStatus{STATUS:n}, byAge{d30,d45,d60,d90},
     * eligible, docs, oldRoots, pins, versionReq3, chars, held, unreadable}. [days]: the switch, or 30 while it is off. Numbers and
     * state names only. [versionReq3]: the version requests a 3-day keep would remove now. */
    fun count(port:AndroidSqlPort,names:Set<String>,now:Long,retire:Retire,versionReq3:Int?):JSONObject? {
        val days=if(retire.on) retire.days else DbRetire.COUNT_DAYS
        val cutoff=cutoffFor(now,days)
        val p=plan(port,names,retire,cutoff) ?: return null
        val current=p.all.filter { it.scope==retire.scope }
        val byStatus=JSONObject();current.forEach { q -> val k=q.row?.status?.name ?: "UNREADABLE";byStatus.put(k,byStatus.optInt(k)+1) }
        val byAge=JSONObject();AGES.forEach { d -> val c=cutoffFor(now,d);byAge.put("d$d",current.count { retires(it,c) }) }
        val eligible=p.rows.count { it.scope==retire.scope }
        // Ids named only by the old selections' rows and headers: their requests are no longer held by them once those go.
        val oldNamed=HashSet<String>();val nowNamed=HashSet<String>()
        port.query("SELECT scope,payload FROM $ROWS").forEach { r -> (if(r["scope"]==retire.scope) nowNamed else oldNamed)+=named(r["payload"].toString()) }
        if(ROOTS in names) port.query("SELECT scope,header FROM $ROOTS").forEach { r -> (if(r["scope"]==retire.scope) nowNamed else oldNamed)+=named(r["header"].toString()) }
        return JSONObject().put("days",days).put("cutoffMs",cutoff)
            .put("scopes",(p.all.map { it.scope }+p.roots.keys).toSet().size)
            .put("bySelection",JSONObject().put("current",current.size).put("old",p.all.size-current.size))
            .put("byStatus",byStatus).put("byAge",byAge).put("eligible",eligible).put("docs",p.docs.size)
            .put("oldRoots",p.roots.keys.count { it!=retire.scope }).put("pins",(oldNamed-nowNamed).size)
            .put("versionReq3",versionReq3 ?: -1)
            .put("chars",p.rows.sumOf { it.chars.toLong() }+p.docChars+p.headerChars).put("held",p.held)
            .put("unreadable",p.all.count { it.row==null })
    }
}
