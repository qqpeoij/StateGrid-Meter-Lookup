package cn.tongshi.lookup;

/** Distinguishes a fresh app opening from returning from a tool launched by this activity. */
final class AppOpenTracker {
    private boolean hasResumed,toolPending,ordinaryBackground,returnedFromTool,forceLauncher,stoppedForTool;
    AppOpenTracker(int savedBits){
        hasResumed=(savedBits&1)!=0;toolPending=(savedBits&2)!=0;ordinaryBackground=(savedBits&4)!=0;
        returnedFromTool=(savedBits&8)!=0;forceLauncher=(savedBits&16)!=0;stoppedForTool=(savedBits&32)!=0;
    }
    int state(){return (hasResumed?1:0)|(toolPending?2:0)|(ordinaryBackground?4:0)|
            (returnedFromTool?8:0)|(forceLauncher?16:0)|(stoppedForTool?32:0);}
    void beginTool(){toolPending=true;returnedFromTool=false;}
    void toolReturned(){
        // A permission result can arrive after onResume. It must not suppress a later real opening.
        if(toolPending||stoppedForTool)returnedFromTool=true;
        toolPending=false;
    }
    void launchFailed(){toolPending=false;returnedFromTool=false;stoppedForTool=false;}
    void stopped(){
        if(toolPending)stoppedForTool=true;
        else{ordinaryBackground=true;returnedFromTool=false;stoppedForTool=false;}
    }
    void launcherOpened(){forceLauncher=true;}
    boolean resumed(){return resumed(true);}
    boolean resumed(boolean resetOnBackground){
        boolean fresh=forceLauncher
                || (resetOnBackground&&ordinaryBackground&&!returnedFromTool&&!stoppedForTool)
                || (!hasResumed&&!toolPending&&!returnedFromTool&&!stoppedForTool);
        hasResumed=true;toolPending=false;ordinaryBackground=false;returnedFromTool=false;
        forceLauncher=false;stoppedForTool=false;
        return fresh;
    }
}
