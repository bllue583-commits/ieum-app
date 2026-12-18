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

    /** One queue row, decoded once per run (F): [row] null when its payload is not one row; [decoded] false when it does not
     * decode at all; [all] and [open] the operation ids it names (all: pending, versions, audit notes; open: pending, audit). */
    class QueueRow(val scope:String,val documentId:String,val chars:Int,val row:Row?,val decoded:Boolean,val all:Set<String>,val open:Set<String>)
    /** One queue header (`discovery_queue_roots`), the same way. */
    class Header(val scope:String,val chars:Int,val decoded:Boolean,val all:Set<String>,val open:Set<String>)
    class Queue(val rows:List<QueueRow>,val headers:List<Header>)
    private class Decoded(val state:kr.co.ieum.discovery.DiscoveryStore.State?,val all:Set<String>,val open:Set<String>)
    private fun decode(text:String):Decoded = try {
        val s=DiscoveryStateCodec.decode(Base64.getDecoder().decode(text));val all=HashSet<String>();val open=HashSet<String>()
        s.rows.values.forEach { r -> r.pending?.let { all+=it.operationId;open+=it.operationId };r.versions.forEach { v -> all+=v.operationId } }
        s.audit.forEach { a -> a.substringAfter(':',"").takeIf { it.isNotEmpty() }?.let { all+=it;open+=it } }
        Decoded(s,all,open)
    } catch(e:Exception) { Decoded(null,emptySet(),emptySet()) }
    /** Every queue row and header of every scope, decoded once. */
    fun queue(port:AndroidSqlPort,names:Set<String>):Queue {
        val rows=if(ROWS !in names) emptyList() else port.query("SELECT scope,document_id,payload FROM $ROWS").map { r ->
            val text=r["payload"].toString();val d=decode(text)
            QueueRow(r["scope"].toString(),r["document_id"].toString(),text.length,d.state?.rows?.values?.singleOrNull(),d.state!=null,d.all,d.open)
        }
        val headers=if(ROOTS !in names) emptyList() else port.query("SELECT scope,header FROM $ROOTS").map { r ->
            val text=r["header"].toString();val d=decode(text);Header(r["scope"].toString(),text.length,d.state!=null,d.all,d.open)
        }
        return Queue(rows,headers)
    }
    /** The ids the queue still names once [goneRows] and the headers of [goneScopes] are gone; null when anything left does not
     * decode (the prune then skips, QUEUE_UNREADABLE). first: all, second: open. */
    fun named(q:Queue,goneRows:Set<Pair<String,String>> =emptySet(),goneScopes:Set<String> =emptySet()):Pair<Set<String>,Set<String>>? {
        val all=HashSet<String>();val open=HashSet<String>()
        for(r in q.rows) { if(r.scope to r.documentId in goneRows) continue;if(!r.decoded) return null;all+=r.all;open+=r.open }
        for(h in q.headers) { if(h.scope in goneScopes) continue;if(!h.decoded) return null;all+=h.all;open+=h.open }
        return all to open
    }
    fun before(row:Row,cutoff:Long):Boolean = row.metadata!=null && DiscoveryCutoff.before(row.metadata.displayName ?: "",row.metadata.modifiedMs ?: 0L,cutoff)
    fun finished(row:Row):Boolean = row.pending==null && row.status in FINISHED
    /** A row of the selection in force that retires at [cutoff]. */
    fun retires(q:QueueRow,cutoff:Long):Boolean = q.row!=null && before(q.row,cutoff) && finished(q.row)

    /** The plan at [cutoff]: the queue rows ([rows], by key), the old selections' headers and policy rows ([oldScopes]) and the
     * document rows ([docs], by root and document id) that go, with the counts of [count]. Rows of the selection in force that
     * stay: [held] (old, not finished), [recent] (after the cutoff), [noMeta] (no payload or no metadata to judge by). */
    class Plan(val rows:List<QueueRow>,val oldScopes:Set<String>,val docs:List<Pair<String,String>>,val docChars:Long,val headerChars:Long,
               val held:Int,val recent:Int,val noMeta:Int,val all:List<QueueRow>,val roots:Map<String,Int>)
    fun plan(port:AndroidSqlPort,names:Set<String>,q:Queue,retire:Retire,cutoff:Long):Plan? {
        if(retire.scope==null || ROWS !in names) return null
        val all=q.rows
        val roots=q.headers.associate { it.scope to it.chars }
        val gone=ArrayList<QueueRow>();var held=0;var recent=0;var noMeta=0
        for(r in all) {
            if(r.scope!=retire.scope) { gone+=r;continue }
            val row=r.row
            if(row?.metadata==null) { noMeta++;continue }
            if(!before(row,cutoff)) { recent++;continue }
            if(finished(row)) gone+=r else held++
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
        return Plan(gone,oldScopes,docs,docChars,headerChars,held,recent,noMeta,all,roots)
    }
    /** The cutoff the plan uses: switched on, the later of the stored one and today's (D: a switch moved from 30 to 60 days
     * keeps the 30-day cutoff, never lowered); off, the 30-day line the counts are made at. */
    fun cutoffInForce(port:AndroidSqlPort,now:Long,retire:Retire):Long =
        if(retire.on) maxOf(storedCutoff(port),cutoffFor(now,retire.days)) else cutoffFor(now,DbRetire.COUNT_DAYS)

    /** Heartbeat `dbRetire` (9-2 #3): {days, retireDays, keepDays, cutoffMs, scopes, bySelection{current,old}, byStatus{STATUS:n},
     * byAge{d30,d45,d60,d90}, eligible, held, recent, noMeta, docs, oldRoots, pins, versionReq3, chars, unreadable}; the prune adds
     * storedCutoffMs, copyWaitMs, charsAfterRetire and ms. [days]: the line counted at (the switch, or 30 while it is off);
     * [retireDays]/[keepDays]: the switches in force. Numbers and state names only. [versionReq3]: the version requests a 3-day
     * keep would remove now (-1: not known). bySelection.current = eligible + held + recent + noMeta. */
    fun count(port:AndroidSqlPort,names:Set<String>,q:Queue,now:Long,retire:Retire,versionReq3:Int?):JSONObject? {
        val days=if(retire.on) retire.days else DbRetire.COUNT_DAYS
        val cutoff=cutoffInForce(port,now,retire)
        val p=plan(port,names,q,retire,cutoff) ?: return null
        val current=p.all.filter { it.scope==retire.scope }
        val byStatus=JSONObject();current.forEach { r -> val k=r.row?.status?.name ?: "UNREADABLE";byStatus.put(k,byStatus.optInt(k)+1) }
        val byAge=JSONObject();AGES.forEach { d -> val c=cutoffFor(now,d);byAge.put("d$d",current.count { retires(it,c) }) }
        val eligible=p.rows.count { it.scope==retire.scope }
        // Ids named only by the old selections' rows and headers: their requests are no longer held by them once those go.
        val oldNamed=HashSet<String>();val nowNamed=HashSet<String>()
        q.rows.forEach { r -> (if(r.scope==retire.scope) nowNamed else oldNamed)+=r.all }
        q.headers.forEach { h -> (if(h.scope==retire.scope) nowNamed else oldNamed)+=h.all }
        return JSONObject().put("days",days).put("retireDays",retire.days).put("keepDays",retire.keepDays).put("cutoffMs",cutoff)
            .put("scopes",(p.all.map { it.scope }+p.roots.keys).toSet().size)
            .put("bySelection",JSONObject().put("current",current.size).put("old",p.all.size-current.size))
            .put("byStatus",byStatus).put("byAge",byAge).put("eligible",eligible).put("docs",p.docs.size)
            .put("oldRoots",p.roots.keys.count { it!=retire.scope }).put("pins",(oldNamed-nowNamed).size)
            .put("versionReq3",versionReq3 ?: -1)
            .put("chars",p.rows.sumOf { it.chars.toLong() }+p.docChars+p.headerChars).put("held",p.held)
            .put("recent",p.recent).put("noMeta",p.noMeta)
            .put("unreadable",p.all.count { it.row==null })
    }
}
