package cn.tongshi.lookup;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Maps user choices to the camera driver's actual discrete zoom ratio table. */
public final class ZoomSteps {
    private final int[] indices;
    private final int[] ratios;

    public ZoomSteps(List<Integer> reported, int maximumIndex) {
        List<Integer> validIndices = new ArrayList<>(), validRatios = new ArrayList<>();
        int previous = 0;
        if (reported != null && maximumIndex > 0) {
            int end = Math.min(maximumIndex, reported.size() - 1);
            for (int i = 0; i <= end; i++) {
                Integer ratio = reported.get(i);
                if (ratio != null && ratio >= 100 && ratio > previous && ratio <= 10000) {
                    validIndices.add(i); validRatios.add(ratio); previous = ratio;
                }
            }
        }
        if (validIndices.size() < 2) {
            indices = new int[]{0}; ratios = new int[]{100};
        } else {
            indices = new int[validIndices.size()]; ratios = new int[validRatios.size()];
            for (int i = 0; i < indices.length; i++) {
                indices[i] = validIndices.get(i); ratios[i] = validRatios.get(i);
            }
        }
    }

    public boolean supported() { return indices.length > 1; }
    public double minimum() { return ratios[0] / 100.0; }
    public double maximum() { return ratios[ratios.length - 1] / 100.0; }

    public int closestIndex(double requested) {
        double bounded = Math.max(minimum(), Math.min(maximum(), requested));
        int best = 0;
        double distance = Double.MAX_VALUE;
        for (int i = 0; i < ratios.length; i++) {
            double error = Math.abs(Math.log((ratios[i] / 100.0) / bounded));
            if (error < distance) { distance = error; best = i; }
        }
        return indices[best];
    }

    public double ratioAt(int index) {
        for (int i = 0; i < indices.length; i++) if (indices[i] == index) return ratios[i] / 100.0;
        return minimum();
    }

    public int indexForProgress(int progress) {
        double fraction = Math.max(0, Math.min(1000, progress)) / 1000.0;
        return closestIndex(minimum() * Math.pow(maximum() / minimum(), fraction));
    }

    public int progressForIndex(int index) {
        if (!supported()) return 0;
        return Math.max(0, Math.min(1000, (int) Math.round(1000
                * Math.log(ratioAt(index) / minimum()) / Math.log(maximum() / minimum()))));
    }

    public int[] shortcuts() {
        List<Integer> choices = new ArrayList<>();
        for (double target : new double[]{1, 1.5, 2, 3}) {
            int index = closestIndex(target);
            if (!choices.contains(index)) choices.add(index);
        }
        int[] result = new int[choices.size()];
        for (int i = 0; i < result.length; i++) result[i] = choices.get(i);
        return result;
    }

    public static String label(double ratio) {
        if (Math.abs(ratio - Math.rint(ratio)) < .025) return (int) Math.rint(ratio) + "×";
        return String.format(Locale.ROOT, "%.1f×", ratio);
    }
}
