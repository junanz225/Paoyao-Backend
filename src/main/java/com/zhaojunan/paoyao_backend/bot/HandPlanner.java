package com.zhaojunan.paoyao_backend.bot;

import java.util.ArrayList;
import java.util.List;

import static com.zhaojunan.paoyao_backend.bot.Move.*;

/**
 * Finds the best way to split a hand into plays ("the art of splitting") and what it is worth.
 * Unit: roughly one turn needed to get rid of a hopeless card. Weak cards cost, bombs are assets (negative).
 */
final class HandPlanner {

    record Plan(double cost, int plays) {}

    private static final double[] BOMB = {0, 0, 0, .05, .70, 1.2, 1.75, 2.1, 2.5, 2.8, 2.8, 2.8, 2.8, 2.8, 2.8, 2.8, 2.8};
    private static final double STRAIGHT = .95, STRAIGHT_LONGER = -.07, STRAIGHT_TOP = -.035;
    private static final double DOUBLE = .75, DOUBLE_LONGER = -.10, DOUBLE_TOP = -.03;
    private static final double INF = 1e9;

    /** What a bomb is worth keeping. */
    static double bombValue(int strength) {
        int tier = strength / 100;
        return BOMB[tier] + (tier == 3 ? .8 : .25) * (strength % 100) / 14;
    }

    private static double single(int r) {
        return r == RED ? .1 : r == BLACK ? .2 : 1.05 - .7 * (r / 12.0) * (r / 12.0);
    }

    private static double pair(int r) { return 1.0 - .8 * (r / 12.0) * (r / 12.0); }

    // Straights still open while scanning ranks upwards: up to two single ones and one double one,
    // each at length 1, 2 or 3+. State = SINGLES index * 4 + double length.
    private static final int[][] SINGLES = {{0, 0}, {0, 1}, {0, 2}, {0, 3}, {1, 1}, {1, 2}, {1, 3}, {2, 2}, {2, 3}, {3, 3}};
    private static final int STATES = SINGLES.length * 4;

    private record Step(int to, int cards, int starts, int longer, int closes, int dStarts, int dLonger, int dCloses) {}
    private static final Step[][] STEPS = new Step[STATES][];

    static {
        for (int s = 0; s < STATES; s++) {
            List<Step> steps = new ArrayList<>();
            int[] open = SINGLES[s / 4];
            int d = s % 4;
            for (int x : next(open[0])) for (int y : next(open[1])) for (int z : next(d)) {
                int lo = Math.min(x, y), hi = Math.max(x, y), idx = 0;
                while (SINGLES[idx][0] != lo || SINGLES[idx][1] != hi) idx++;
                int starts = 0, longer = 0, closes = 0;
                for (int[] c : new int[][]{{open[0], x}, {open[1], y}}) {
                    if (c[0] == 0 && c[1] == 1) starts++;
                    if (c[0] == 3 && c[1] == 3) longer++;
                    if (c[0] == 3 && c[1] == 0) closes++;
                }
                steps.add(new Step(idx * 4 + z, (x > 0 ? 1 : 0) + (y > 0 ? 1 : 0) + (z > 0 ? 2 : 0), starts, longer, closes,
                        d == 0 && z == 1 ? 1 : 0, d == 3 && z == 3 ? 1 : 0, d == 3 && z == 0 ? 1 : 0));
            }
            STEPS[s] = steps.toArray(new Step[0]);
        }
    }

    private static int[] next(int length) {
        return switch (length) { case 0 -> new int[]{0, 1}; case 1 -> new int[]{2}; case 2 -> new int[]{3}; default -> new int[]{3, 0}; };
    }

    private final double hurry; // added per play: how much we want to be out soon
    private final double[][] rest = new double[RANKS][9];
    private final int[][] restPlays = new int[RANKS][9];

    HandPlanner(double hurry) {
        this.hurry = hurry;
        for (int r = 0; r < BLACK; r++)
            for (int k = 1; k <= 8; k++) {
                rest[r][k] = INF;
                for (int take = 1; take <= k; take++) {
                    double c = take == 1 ? single(r) : take == 2 ? pair(r) : -bombValue(bombStrength(take, r));
                    c += hurry + rest[r][k - take];
                    if (c < rest[r][k]) { rest[r][k] = c; restPlays[r][k] = 1 + restPlays[r][k - take]; }
                }
            }
    }

    Plan plan(int[] hand) {
        int[] n = hand.clone();
        Plan jokers = jokers(n[BLACK], n[RED]);
        Plan best = scan(n);
        // Rockets tie the 4s and aces together, so try every way to use up to two of them
        if (n[ACE] >= 1)
            for (int f = 2; f <= n[FOUR]; f++) {
                double v = hurry - bombValue(bombStrength(2 * f, 14));
                n[ACE]--; n[FOUR] -= f;
                best = better(best, scan(n), v, 1);
                if (n[ACE] >= 1)
                    for (int g = 2; g <= Math.min(f, n[FOUR]); g++) {
                        n[ACE]--; n[FOUR] -= g;
                        best = better(best, scan(n), v + hurry - bombValue(bombStrength(2 * g, 14)), 2);
                        n[ACE]++; n[FOUR] += g;
                    }
                n[ACE]++; n[FOUR] += f;
            }
        return new Plan(best.cost + jokers.cost, best.plays + jokers.plays);
    }

    private static Plan better(Plan a, Plan b, double cost, int plays) {
        return b.cost + cost < a.cost ? new Plan(b.cost + cost, b.plays + plays) : a;
    }

    private Plan jokers(int b, int r) {
        if (b + r == 0) return new Plan(0, 0);
        Plan best = new Plan(b * (single(BLACK) + hurry) + r * (single(RED) + hurry), b + r);
        for (int x = 0; x <= b; x++) for (int y = 0; y <= r; y++)
            if (x + y >= 2) best = better(best, jokers(b - x, r - y), hurry - bombValue(bombStrength(jokerTier(x, y), 13)), 1);
        return best;
    }

    private Plan scan(int[] n) {
        double[] cost = new double[STATES], nc = new double[STATES];
        int[] plays = new int[STATES], np = new int[STATES];
        java.util.Arrays.fill(cost, INF);
        cost[0] = 0;
        for (int r = 0; r <= ACE + 1; r++) { // the extra rank closes whatever is still open
            java.util.Arrays.fill(nc, INF);
            int have = r <= ACE ? n[r] : 0;
            for (int s = 0; s < STATES; s++) {
                if (cost[s] >= INF) continue;
                for (Step t : STEPS[s]) {
                    if (t.cards > have) continue;
                    double c = cost[s] + (r <= ACE ? rest[r][have - t.cards] : 0)
                            + t.starts * (STRAIGHT + hurry) + t.longer * STRAIGHT_LONGER + t.closes * STRAIGHT_TOP * (r - 1)
                            + t.dStarts * (DOUBLE + hurry) + t.dLonger * DOUBLE_LONGER + t.dCloses * DOUBLE_TOP * (r - 1);
                    if (c < nc[t.to]) {
                        nc[t.to] = c;
                        np[t.to] = plays[s] + t.starts + t.dStarts + (r <= ACE ? restPlays[r][have - t.cards] : 0);
                    }
                }
            }
            double[] x = cost; cost = nc; nc = x;
            int[] y = plays; plays = np; np = y;
        }
        double c = cost[0];
        int p = plays[0];
        for (int r = ACE + 1; r < BLACK; r++) { c += rest[r][n[r]]; p += restPlays[r][n[r]]; }
        return new Plan(c, p);
    }
}
