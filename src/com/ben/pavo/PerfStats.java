package com.ben.pavo;

/** Snapshot of the metrics shown by the performance overlay. */
final class PerfStats {
    static final int MAX_CORES = 8;

    float cpuTempC;
    float gpuTempC;
    long cpuHz;
    long cpuMaxHz;
    long gpuHz;
    long gpuMaxHz;
    /** Current configured GPU cap set by the active tuner preset. */
    long gpuCapHz;
    int cpuUsage;
    int gpuUsage;
    int battery = -1;
    long memTotalKb;
    long memAvailKb;
    int memPercent;
    int fps;
    boolean fpsValid;
    int coreCount = MAX_CORES;
    long netRxBps;
    long netTxBps;
    boolean netKnown;

    String targetPkg;
    String targetCls;
    /** Guest game title when the foreground app is a Windows/console emulator. */
    String gameLabel;
    long appRamKb;
    float powerW;
    float batteryTempC;
    boolean charging;
    long chargeCounterUah;
    boolean cpuCapped;
    boolean gpuCapped;
    /** False when the kernel hides the counters (stock SELinux blocks /proc/stat). */
    boolean cpuUsageKnown;
    boolean gpuUsageKnown;
    boolean coreStatsKnown;
    boolean thermalHot;
    String throttle = "NONE";

    /** Fan duty sampled off the main thread (-1 when unavailable). */
    int fanPercent = -1;
    String fanModeLabel;
    /** Active tuner preset read off the main thread. */
    String presetLabel;

    final float[] coreUsage = new float[MAX_CORES];
    final long[] coreHz = new long[MAX_CORES];
    final long[] coreMaxHz = new long[MAX_CORES];
    final boolean[] coreOnline = new boolean[MAX_CORES];
}
