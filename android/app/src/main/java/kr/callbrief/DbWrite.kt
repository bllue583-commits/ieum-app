package kr.callbrief

import android.content.Context
import kr.callbrief.pipeline.Telemetry
import kr.co.callsummary.core.android.ProtectedDatabase
import org.json.JSONObject

/** v5.7: how long the call store's whole-store writes take ([ProtectedDatabase.takeSeals]), per KST day, for the heartbeat's
 * `dbWrite`. Kept in settings [KEY] as counts per time bucket, today and the day before; a process that ends between two
 * heartbeats takes its last writes with it. Numbers only. */
internal object DbWrite {
    const val KEY="dbWrite"
    /** Upper edges in ms, each a quarter over the one before: 50 ms to about 2 minutes; the last bucket takes the rest. */
    val EDGES:List<Long> = generateSequence(50.0) { it*1.25 }.take(36).map { it.toLong() }.toList()
    private const val DAYS=2
    @Volatile private var stored:JSONObject?=null

    /** [seals]: {wall time, ms} each, added to [old] ({day: {max, b: [counts]}}); the last [DAYS] days stay. */
    fun add(old:JSONObject?,seals:List<LongArray>):JSONObject {
        val out=JSONObject((old ?: JSONObject()).toString())
        for(s in seals) {
            val day=Telemetry.day(s[0]);val d=out.optJSONObject(day) ?: JSONObject().put("max",0L).put("b",JSONObject()).also { out.put(day,it) }
            val i=EDGES.indexOfFirst { s[1]<=it }.let { if(it<0) EDGES.size else it }.toString()
            d.put("max",maxOf(d.optLong("max"),s[1]));val b=d.getJSONObject("b");b.put(i,b.optLong(i)+1)
        }
        out.keys().asSequence().toList().sortedDescending().drop(DAYS).forEach { out.remove(it) }
        return out
    }
    /** Before each heartbeat. Never throws. */
    fun note(context:Context) { runCatching {
        val seals=ProtectedDatabase.takeSeals(GeneralLocalStore.DATABASE)
        val settings=SecureSettings(context.applicationContext ?: context)
        val old=settings.snapshot().optJSONObject(KEY)
        stored=if(seals.isEmpty()) old else add(old,seals).also { next -> settings.update { it.put(KEY,next) } }
    } }
    private fun one(o:JSONObject?,day:String):JSONObject {
        val d=o?.optJSONObject(day);val b=d?.optJSONObject("b")
        val counts=(0..EDGES.size).map { b?.optLong(it.toString()) ?: 0L };val n=counts.sum();val max=d?.optLong("max") ?: 0L
        var left=(n+1)/2;val at=counts.indexOfFirst { left-=it;left<=0 }
        return JSONObject().put("day",day).put("n",n).put("p50Ms",if(n==0L) JSONObject.NULL else minOf(EDGES.getOrElse(at) { max },max)).put("maxMs",if(n==0L) JSONObject.NULL else max)
    }
    /** `dbWrite`: {day, n, p50Ms, maxMs, prev{the same of the day before [now]}}. p50Ms is the upper edge of the median's bucket
     * (at most a quarter too high). */
    fun heartbeat(now:Long,o:JSONObject?=stored):JSONObject = one(o,Telemetry.day(now)).put("prev",one(o,Telemetry.day(now-86_400_000L)))
}
