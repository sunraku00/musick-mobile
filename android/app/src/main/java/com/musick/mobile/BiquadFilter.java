package com.musick.mobile;

/**
 * Stereo biquad IIR filter matching Auralys's parametric EQ peaking filter math.
 */
public final class BiquadFilter {
    private final int sampleRate;
    private final double frequency;
    private final double gain;
    private final double q;

    private double b0, b1, b2, a1, a2;
    private double x1L, x2L, y1L, y2L;
    private double x1R, x2R, y1R, y2R;

    public BiquadFilter(int sampleRate, double frequency, double gain, double q) {
        this.sampleRate = sampleRate;
        this.frequency = frequency;
        this.gain = gain;
        this.q = Math.max(0.05, q);
        calculatePeakingCoefficients();
    }

    public void calculatePeakingCoefficients() {
        double a = Math.pow(10.0d, this.gain / 40.0d);
        double omega = (this.frequency * 2.0d * Math.PI) / (double) this.sampleRate;
        double sinOmega = Math.sin(omega);
        double cosOmega = Math.cos(omega);
        double alpha = sinOmega / (this.q * 2.0d);
        double alphaMulA = alpha * a;
        double alphaDivA = alpha / a;
        double a0 = alphaDivA + 1.0d;

        this.b0 = (alphaMulA + 1.0d) / a0;
        double b1Coeff = (cosOmega * (-2.0d)) / a0;
        this.b1 = b1Coeff;
        this.b2 = (1.0d - alphaMulA) / a0;
        this.a1 = b1Coeff;
        this.a2 = (1.0d - alphaDivA) / a0;
    }

    public double processLeft(double x0) {
        double y0 = (b0 * x0) + (b1 * x1L) + (b2 * x2L) - (a1 * y1L) - (a2 * y2L);
        x2L = x1L;
        x1L = x0;
        y2L = y1L;
        y1L = y0;
        return y0;
    }

    public double processRight(double x0) {
        double y0 = (b0 * x0) + (b1 * x1R) + (b2 * x2R) - (a1 * y1R) - (a2 * y2R);
        x2R = x1R;
        x1R = x0;
        y2R = y1R;
        y1R = y0;
        return y0;
    }

    public void reset() {
        x1L = x2L = y1L = y2L = 0.0;
        x1R = x2R = y1R = y2R = 0.0;
    }
}
