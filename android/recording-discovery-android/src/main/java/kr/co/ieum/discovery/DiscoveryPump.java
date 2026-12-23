package kr.co.ieum.discovery;
import java.util.ArrayList;
import java.util.List;

/** One bounded automatic-discovery cycle, shared by Android scheduling and synthetic host tests. */
public final class DiscoveryPump {
    public static final class Cycle {
        public int observed;public final List<String> localOutcomes=new ArrayList<>();
        public boolean folderPaused;
    }
    private final RecordingDiscovery discovery;
    public DiscoveryPump(RecordingDiscovery discovery){this.discovery=discovery;}
    public Cycle run(int metadataPages,int localJobs){
        if(metadataPages<1||metadataPages>32||localJobs<1||localJobs>32)throw new IllegalArgumentException("Bounded cycle required");
        Cycle result=new Cycle();String replay=discovery.processNext();result.localOutcomes.add(replay);
        if(replay.equals("FOLDER_READ_GRANT_MISSING")){result.folderPaused=true;return result;}
        for(int page=0;page<metadataPages;page++)result.observed+=discovery.scanPage();
        for(int job=0;job<localJobs;job++){String outcome=discovery.processNext();result.localOutcomes.add(outcome);
            if(outcome.equals("FOLDER_READ_GRANT_MISSING")){result.folderPaused=true;break;}
            if(outcome.equals("NO_READY_JOB")||outcome.equals("DISCOVERY_RUN_STOPPED"))break;
        }return result;
    }

    /** Keeps going until nothing is left to read or the time is up (one cycle is a few seconds to about 90 seconds).
     * v5.7: the new files first, up to and including their second look (after the quiet time, inside the same budget; at most
     * [STABLE_WAITS] waits before the next step); then, once in a pass, the files that failed before, until [RETRY_FAILURES] of
     * these tries fail. Before, the failed files used up those tries first and the pass ended before a new file's second look. */
    public Cycle runBudget(int metadataPages,long budgetMs,long quietMs){
        if(metadataPages<1||metadataPages>64||budgetMs<1)throw new IllegalArgumentException("Bounded cycle required");
        long deadline=System.nanoTime()+budgetMs*1_000_000L;Cycle result=new Cycle();discovery.beginPass();
        if(!jobs(result,deadline,true,Integer.MAX_VALUE))return result;
        int waits=0;boolean retried=false;
        while(!discovery.isStopped()){
            for(int page=0;page<metadataPages&&System.nanoTime()<deadline;page++){result.observed+=discovery.scanPage();if(!discovery.scanOpen())break;}
            if(!jobs(result,deadline,true,Integer.MAX_VALUE))return result;
            boolean more=canWait(deadline,quietMs);
            if(!retried&&!(more&&waits<STABLE_WAITS)){
                retried=true;if(!jobs(result,deadline,false,RETRY_FAILURES))return result;
                more=canWait(deadline,quietMs);
            }
            if(!more)return result;
            waits++;try{Thread.sleep(quietMs+1000);}catch(InterruptedException e){Thread.currentThread().interrupt();return result;}
        }
        return result;
    }
    static final int STABLE_WAITS=2,RETRY_FAILURES=5;
    /** Some file waits for its second look and there is time left for the quiet time. */
    private boolean canWait(long deadline,long quietMs){return !discovery.isStopped()&&discovery.hasStableWait()&&deadline-System.nanoTime()>=(quietMs+1000)*1_000_000L;}
    /** One job after another until none is left, [failures] of them failed or the time is up. False: the pass is over (no grant, stopped). */
    private boolean jobs(Cycle result,long deadline,boolean fresh,int failures){
        int failed=0;
        while(System.nanoTime()<deadline){
            String outcome=discovery.processNext(fresh);result.localOutcomes.add(outcome);
            if(outcome.equals("FOLDER_READ_GRANT_MISSING")){result.folderPaused=true;return false;}
            if(outcome.equals("DISCOVERY_RUN_STOPPED"))return false;
            if(outcome.equals("NO_READY_JOB"))return true;
            boolean ok=outcome.equals("STORED_LOCAL")||outcome.equals("UNCHANGED_BYTES")||outcome.equals("RECEIPT_RECOVERED");
            if(!ok&&++failed>=failures)return true;
        }
        return true;
    }
}
