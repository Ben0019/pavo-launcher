package com.ben.pavo;

/**
 * Tunable numbers for {@link AutoTdpController}. The unit tests and the closed-loop
 * simulator use the same object, so what is tested is what runs on the device.
 */
final class AutoTdpParams {
    static final int BIAS_EFFICIENT = 0;
    static final int BIAS_BALANCED = 1;
    static final int BIAS_SMOOTH = 2;

    /** Controller step interval. */
    long stepMs = 2000L;

    /** Either junction at or above this trims every domain, ignoring floors. */
    float tripC = 90f;
    /** Thermal ceiling per bias: at or above it only trims, below by a margin it may raise. */
    final float[] ceilingC = {82f, 84f, 87f};
    /** Raises are blocked within this many degrees of the ceiling. */
    float raiseGateC = 2f;

    /** FPS below this fraction of the target means the game is not being held. */
    final float[] lowBand = {0.95f, 0.97f, 0.985f};
    /** FPS at or above this fraction of the target may be harvested without a steady window. */
    float highBand = 1.08f;
    /** A stall is FPS below this absolute value or below this fraction of the target. */
    int stallFps = 20;
    float stallFraction = 0.6f;
    int stallSteps = 2;
    int stallRaiseSteps = 2;

    /** Valid steps after a reset before anything is trimmed. */
    int settleSteps = 3;
    /** A trim followed by FPS below the low band within this many steps is undone. */
    int undoWindowSteps = 3;
    /** Steps with no harvesting after an undo or a trip. */
    int cooldownSteps = 3;
    /** FPS samples considered for "steady", and the allowed spread as a fraction of target. */
    int steadySamples = 3;
    float steadySpread = 0.06f;

    /** Smallest cap as a percentage of the domain's top frequency. */
    int cpuMinPercent = 35;
    int gpuMinPercent = 40;
    /** Calm steps (no undo, no stall) before every ratcheted floor drops one entry. */
    int floorDecaySteps = 150;

    float ceilingFor(int bias) {
        return ceilingC[Math.max(0, Math.min(2, bias))];
    }

    float lowBandFor(int bias) {
        return lowBand[Math.max(0, Math.min(2, bias))];
    }
}
