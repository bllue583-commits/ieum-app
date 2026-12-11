package kr.callbrief.pipeline.review

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneId

/** v5.3 bundle 4 (design v5.3 3 A7/A1 and 10): the sample's own record. Pure functions over one JSON object, so the host
 * tests pin the rules; [ReviewFiles] keeps it in an app-only file (never the settings, which are sealed and rewritten whole,
 * and never the call store: the format-2 watch forbids new tables, roadmap 9 rule 8). Hashes and numbers only.
 *
 * Shape: `{v, items:[{h, c, kind: whole|flag, r: reason code, line, pi0, pi, st, why?, day, atMs, tq, tEnd?}], thrown:{c: ms},
 * pop:{day, eligible:[c], thrown, late, …}, pop1: yesterday's pop, tot:{…}, seeded, popStamp?, pubSig}`.
 *  - **seeded** (12/8 review B1): the first sweep (no file, or a file that could not be read) throws no coins. It marks the
 *    calls already there as `pre` (counted, never drawn), so the frame is "calls after v5.3 came" and nothing v5.2 sent can
 *    be drawn again.
 *  - **pi0** is the chance at the draw, **pi** that times every thinning share (12/8 review B4).
 *  - **items** is the ledger (`status/review-ledger.json` in the mailbox) and, through the items still `queued`, the queue.
 *    `st`: queued → thinned | sent → answered | expired (why: textGone, age, noAnswer) | clipFail (why: a code).
 *  - **thrown** is the "coins thrown" mark per call hash: a call gets its coins once, whatever happens to its result later.
 *  - **pop** counts the day (KST): `eligible` = the calls that entered the population today (the check: `thrown` must equal
 *    it; more means a call got its coins twice), `late` = calls first seen too old to throw on (they would expire at once).
 * Item hash `h` = [Review.hash] of the item key, `c` = of the call key (SHA-256, first 24 hex). */
internal object ReviewLedger {
    const val PATH="status/review-ledger.json"
    const val SCHEMA="ieum.review.ledger.v1"
    /** A call first seen older than this is not thrown on: its words go 3 days after the result when the store is 60 % full,
     * so an item drawn from it would expire at once (design 3 A7-누구: "늦게 도착한 옛 묶음에는 던지지 않는다"). */
    const val THROW_MAX_AGE_MS=3*86_400_000L
    /** Items whose story is over stay this long (the mailbox's git history keeps every older version). */
    const val KEEP_DONE_MS=45*86_400_000L
    /** Thrown marks outlive the calls the sweep can see ([Review.KEEP_MS], 7 days). */
    const val THROWN_KEEP_MS=9*86_400_000L
    /** The published file (12/8 review B5): every item still open (queued or sent, never cut), then the newest items that
     * ended in the last 14 days, as many as fit under [PUBLISH_MAX] together with the open ones. More open items than that
     * are all published (G2). The mailbox's git history keeps the rest; the file the phone rewrites stays small. */
    const val PUBLISH_MS=14*86_400_000L
    const val PUBLISH_MAX=600
    const val WHOLE="whole"
    const val FLAG="flag"
    val SKIPS=listOf("skipUnplugged","skipCall","skipBusy")
    private val COUNTS=listOf("selected","thinned","sent","answered","expired","clipFail")
    private val KST:ZoneId=ZoneId.of("Asia/Seoul")

    fun hash(key:String)=java.security.MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }.take(24)
    /** The KST day as a number (20261207): the ledger and the heartbeat carry numbers. */
    fun dayOf(ms:Long):Int = Instant.ofEpochMilli(ms).atZone(KST).toLocalDate().let { it.year*10000+it.monthValue*100+it.dayOfMonth }

    fun parse(text:String?):JSONObject = parseOrNull(text) ?: fresh()
    fun parseOrNull(text:String?):JSONObject? = runCatching { JSONObject(text ?: "") }.getOrNull()?.takeIf { it.optInt("v")==1 }
    /** A file that could not be read (12/8 review B2): a fresh state that says so, counted in `tot.ledgerReset`. */
    fun reset(old:JSONObject?=null):JSONObject = fresh().also { inc(tot(it),"ledgerReset",(old?.optJSONObject("tot")?.optInt("ledgerReset",0) ?: 0)+1) }
    fun fresh():JSONObject = JSONObject().put("v",1).put("items",JSONArray()).put("thrown",JSONObject()).put("tot",JSONObject())
    fun items(s:JSONObject):List<JSONObject> = s.optJSONArray("items")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } } ?: emptyList()
    fun queued(s:JSONObject)=items(s).filter { it.optString("st")=="queued" }
    private fun setItems(s:JSONObject,l:List<JSONObject>) { s.put("items",JSONArray(l)) }
    private fun thrown(s:JSONObject)=s.optJSONObject("thrown") ?: JSONObject().also { s.put("thrown",it) }
    private fun inc(o:JSONObject,k:String,n:Int=1) { if(n!=0) o.put(k,o.optInt(k,0)+n) }

    /** Today's counts (a new day moves the old ones to `pop1`). */
    fun pop(s:JSONObject,now:Long):JSONObject {
        val d=dayOf(now)
        val p=s.optJSONObject("pop")
        // Never back to an earlier day (12/8 review G1): a count stamped with an older time goes to today.
        // A day more than one ahead of today (the clock once ran into the future) comes back to today, else the day's room
        // would stay used up until that date (12/10 review 1).
        if(p!=null && p.optInt("day")>dayOf(now+86_400_000L)) { p.put("day",d);return p }
        if(p!=null && p.optInt("day")>=d) return p
        if(p!=null) { p.put("eligibleN",p.optJSONArray("eligible")?.length() ?: 0);p.remove("eligible");s.put("pop1",p) }
        return JSONObject().put("day",d).put("eligible",JSONArray()).also { s.put("pop",it) }
    }
    private fun tot(s:JSONObject)=s.optJSONObject("tot") ?: JSONObject().also { s.put("tot",it) }
    /** One count, for the day and in total, under the item's kind. */
    private fun count(s:JSONObject,now:Long,kind:String,what:String,n:Int=1) {
        if(n==0) return
        inc(pop(s,now),what,n)
        val t=tot(s);val k=t.optJSONObject(kind) ?: JSONObject().also { t.put(kind,it) };inc(k,what,n)
    }
    private fun end(s:JSONObject,now:Long,e:JSONObject,st:String,why:String?=null,tEnd:Long=now) {
        e.put("st",st).put("tEnd",tEnd);if(why!=null) e.put("why",why) else e.remove("why")
        count(s,now,e.optString("kind"),st)
    }

    /** The first sweep (B1): every call there now is marked `pre` (no coins), so only calls that come later are drawn. */
    fun seed(s:JSONObject,calls:List<ReviewPick.Call>,now:Long):Int {
        val marks=thrown(s);var n=0
        for(c in calls) { val ch=hash(c.key);if(!marks.has(ch)) { marks.put(ch,-now);n++ } }
        inc(pop(s,now),"pre",n);inc(tot(s),"pre",n);s.put("seeded",now)
        return n
    }

    /** The hourly sweep's coins. [calls]: the population right now ([Review.calls]: analyzed work calls of the last 7 days with
     * their recording and their words); each call not thrown on yet gets [ReviewPick.coins] once, if it is not older than
     * [THROW_MAX_AGE_MS] (else it is marked and counted `late`). Returns the items drawn. */
    fun throwCoins(s:JSONObject,calls:List<ReviewPick.Call>,now:Long,w:Double,q:Double,random:java.util.Random):List<ReviewPick.Item> {
        val marks=thrown(s);val p=pop(s,now);val today=dayOf(now)
        val elig=p.optJSONArray("eligible") ?: JSONArray().also { p.put("eligible",it) }
        val seen=(0 until elig.length()).map { elig.optString(it) }.toMutableSet()
        val out=ArrayList<ReviewPick.Item>()
        val list=items(s).toMutableList()
        for(c in calls) {
            val ch=hash(c.key)
            if(marks.has(ch)) {
                continue // its coins were thrown before (and counted in that day's population)
            }
            if(now-c.atMs>THROW_MAX_AGE_MS) { marks.put(ch,-now);inc(p,"late");inc(tot(s),"late");continue }
            if(ch !in seen) { seen+=ch;elig.put(ch) }
            val drawn=ReviewPick.coins(c,w,q,random)
            marks.put(ch,now);inc(p,"thrown");inc(tot(s),"thrown")
            for(i in drawn) {
                val kind=if(i.random) WHOLE else FLAG
                list+=JSONObject().put("h",hash(i.key)).put("c",ch).put("kind",kind).put("r",i.kind.code).put("line",i.line).put("pi0",i.pi).put("pi",i.pi)
                    .put("st","queued").put("day",today).put("atMs",c.atMs).put("tq",now)
                count(s,now,kind,"selected")
            }
            out+=drawn
        }
        setItems(s,list)
        return out
    }

    /** Waiting items that can no longer be sent: `expired` with the reason ([ReviewPick.expiry]). [available]: call hashes
     * that may be sent now; null when the population was not read this hour (B6: nothing new), then age only. */
    fun expire(s:JSONObject,available:Set<String>?,now:Long,keepMs:Long=Review.KEEP_MS):Int {
        var n=0
        for(e in queued(s)) {
            val why=ReviewPick.expiry(e.optLong("atMs"),now,available==null || e.optString("c") in available,keepMs) ?: continue
            end(s,now,e,"expired",why);n++
        }
        return n
    }

    /** Before a run sends: [ReviewPick.thin] on the queue against [left], the day's share still unsent. The kept items' pi is
     * multiplied by their share; the others are `thinned`. Returns the queue to send, whole calls first, then newest. */
    fun thin(s:JSONObject,left:Int,now:Long,random:java.util.Random):List<JSONObject> {
        val q=queued(s)
        val t=ReviewPick.thin(q,{ it.optString("kind")==WHOLE },left,random)
        for((e,share) in t.keep) if(share!=1.0) e.put("pi",e.optDouble("pi")*share)
        for(e in t.dropped) end(s,now,e,"thinned")
        return t.keep.map { it.first }.sortedWith(compareBy<JSONObject> { if(it.optString("kind")==WHOLE) 0 else 1 }.thenByDescending { it.optLong("atMs") })
    }

    /** One send run's start (B7, 12/8 review M1): items whose clip is already up ([up]: item hash → when it went up) are
     * marked sent first, then the queue expires against [available] and is thinned against the room left, [left] minus
     * those. No room: nothing to send (thinning keeps everything when its share is 0 or less, so that is never asked).
     * Returns the kinds recovered and the queue to send. */
    fun prepare(s:JSONObject,up:Map<String,Long>,available:Set<String>,left:Int,now:Long,random:java.util.Random):Pair<List<String>,List<JSONObject>> {
        val back=queued(s).mapNotNull { e -> up[e.optString("h")]?.let { at -> sent(s,e.optString("h"),now,at);e.optString("kind") } }
        expire(s,available,now)
        val room=left-back.size
        return back to (if(room<=0) emptyList() else thin(s,room,now,random))
    }

    private fun byH(s:JSONObject,h:String)=items(s).lastOrNull { it.optString("h")==h }
    /** [atMs]: when the clip went up, when known to be earlier than [now] (a recovered upload, B7): the item's tEnd; the
     * count is today's (G1). */
    fun sent(s:JSONObject,h:String,now:Long,atMs:Long=now) { byH(s,h)?.takeIf { it.optString("st")=="queued" }?.let { end(s,now,it,"sent",tEnd=atMs) } }
    fun clipFail(s:JSONObject,h:String,now:Long,code:String) { byH(s,h)?.takeIf { it.optString("st")=="queued" }?.let { end(s,now,it,"clipFail",code) } }
    fun answered(s:JSONObject,h:String,now:Long) { byH(s,h)?.takeIf { it.optString("st")=="sent" }?.let { end(s,now,it,"answered") } }
    /** A sent clip taken down unanswered ([Review.KEEP_MS] after it went up). */
    fun noAnswer(s:JSONObject,h:String,now:Long) { byH(s,h)?.takeIf { it.optString("st")=="sent" }?.let { end(s,now,it,"expired","noAnswer") } }
    /** Turned off (B3): what was waiting or out for an answer ends as `expired` (why `off`), so answered ÷ sent stays true. */
    fun off(s:JSONObject,now:Long):Int {
        var n=0
        for(e in items(s)) { val st=e.optString("st");if(st=="queued" || st=="sent") { end(s,now,e,"expired","off");n++ } }
        // G3: turned on again, the calls of the time it was off are marked pre, not drawn (the frame: calls while on).
        s.remove("seeded");s.remove("popStamp")
        return n
    }
    /** Why a run stopped before its queue was empty (one of [SKIPS]). */
    fun skip(s:JSONObject,now:Long,why:String) { require(why in SKIPS);inc(pop(s,now),why);inc(tot(s),why) }

    /** Old marks and finished items go; queued ones stay until they are sent or expire. */
    fun prune(s:JSONObject,now:Long) {
        setItems(s,items(s).filter { it.optString("st")=="queued" || now-it.optLong("tEnd",it.optLong("tq",now))<KEEP_DONE_MS })
        val m=thrown(s)
        for(k in m.keys().asSequence().toList()) if(now-Math.abs(m.optLong(k))>=THROWN_KEEP_MS) m.remove(k)
    }

    /** `status/review-ledger.json`: each item drawn in the last [PUBLISH_MS] or still open, with its chances (pi0 at the
     * draw, pi after thinning) and what became of it. Hashes, codes and numbers only. */
    fun published(s:JSONObject,now:Long):JSONObject = JSONObject().put("schema",SCHEMA).put("atMs",now)
        // G4: an empty file after a reset tells itself apart from a normal empty one.
        .put("seeded",s.optLong("seeded",0)).put("ledgerReset",s.optJSONObject("tot")?.optInt("ledgerReset",0) ?: 0)
        .put("note","뽑힌 확인 요청마다 뽑힐 확률(pi0 뽑힐 때, pi 솎은 뒤)과 상태. 최근 14일과 아직 열린 것. 해시와 숫자만.")
        .put("items",JSONArray().apply { for(e in publishable(s,now)) put(JSONObject().put("h",e.optString("h")).put("c",e.optString("c")).put("kind",e.optString("kind"))
            .put("r",e.optString("r")).put("pi0",e.optDouble("pi0",e.optDouble("pi"))).put("pi",e.optDouble("pi")).put("st",e.optString("st"))
            .put("why",e.optString("why").takeIf { e.has("why") } ?: JSONObject.NULL).put("day",e.optInt("day"))) })
    /** Every open item, then the newest closed ones of the window in the room left (G2: the cap never cuts an open one). */
    private fun publishable(s:JSONObject,now:Long):List<JSONObject> {
        val all=items(s)
        val open=all.filter { e -> e.optString("st").let { it=="queued" || it=="sent" } }.toSet()
        val closed=all.filter { e -> e !in open && now-e.optLong("tEnd",e.optLong("tq",now))<PUBLISH_MS }.takeLast((PUBLISH_MAX-open.size).coerceAtLeast(0)).toSet()
        return all.filter { it in open || it in closed }
    }
    /** The published text's signature without the time: the sweep uploads only when it changed. */
    fun signature(s:JSONObject,now:Long):String = hash(published(s,now).put("atMs",0).toString())

    /** The heartbeat's part: `metaV`, `pop` (today) and `pop1` (yesterday) without the hash list, `k` the totals by kind,
     * `thrown`, `late`, the stop reasons, and `queued`. Numbers only. */
    fun heartbeat(s:JSONObject?):JSONObject {
        val o=JSONObject().put("metaV",Review.META_V)
        s ?: return o
        fun day(p:JSONObject?)=p?.let { JSONObject().put("day",it.optInt("day")).put("eligible",it.optJSONArray("eligible")?.length() ?: it.optInt("eligibleN",0))
            .apply { for(k in listOf("thrown","late","pre")+COUNTS+SKIPS) put(k,it.optInt(k,0)) } }
        s.optJSONObject("pop")?.let { o.put("pop",day(it)) }
        s.optJSONObject("pop1")?.let { o.put("pop1",day(it)) }
        val t=s.optJSONObject("tot") ?: JSONObject()
        o.put("k",JSONObject().apply { for(kind in listOf(WHOLE,FLAG)) put(kind,JSONObject().apply { val k=t.optJSONObject(kind);for(c in COUNTS) put(c,k?.optInt(c,0) ?: 0) }) })
        o.put("thrown",t.optInt("thrown",0)).put("late",t.optInt("late",0)).put("pre",t.optInt("pre",0)).put("ledgerReset",t.optInt("ledgerReset",0))
        for(k in SKIPS) o.put(k,t.optInt(k,0))
        o.put("queued",queued(s).size)
        return o
    }
}

/** The app-only file of [ReviewLedger] (no backup). One lock for the process: the hourly sweep and [ReviewWork] both edit it.
 * Written to a temporary file, synced to the disk, and renamed, so a crash or a power cut leaves the old or the new state,
 * never half of one (12/8 review B2). A file that cannot be read is moved to `.bad` (one kept) and the state starts again,
 * counted as `ledgerReset` (it would otherwise pass for a fresh start and hide calls thrown on twice). */
internal object ReviewFiles {
    const val NAME="review-ledger.json"
    private val LOCK=Any()
    fun file(dir:File)=File(dir,NAME)
    private fun load(dir:File,move:Boolean):JSONObject? {
        val target=file(dir)
        if(!target.isFile) return null
        // A read that failed (not a text that failed to parse) is not a broken file: it throws, and nothing is reset.
        val text=target.readText()
        ReviewLedger.parseOrNull(text)?.let { return it }
        if(move) { val bad=File(dir,"$NAME.bad");bad.delete();if(!target.renameTo(bad)) target.delete() }
        return ReviewLedger.reset(runCatching { JSONObject(text) }.getOrNull())
    }
    fun read(dir:File):JSONObject? = synchronized(LOCK) { runCatching { load(dir,move=false) }.getOrNull() }
    fun <T> edit(dir:File,f:(JSONObject)->T):T = synchronized(LOCK) {
        val target=file(dir)
        val s=load(dir,move=true) ?: ReviewLedger.fresh()
        val out=f(s)
        dir.mkdirs()
        val tmp=File(dir,"$NAME.tmp")
        java.io.FileOutputStream(tmp).use { o -> o.write(s.toString().toByteArray());o.fd.sync() }
        if(!tmp.renameTo(target)) { target.delete();if(!tmp.renameTo(target)) throw java.io.IOException("REVIEW_LEDGER_WRITE") }
        out
    }
}
