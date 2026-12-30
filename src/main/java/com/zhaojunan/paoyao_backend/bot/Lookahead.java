package com.zhaojunan.paoyao_backend.bot;

import com.zhaojunan.paoyao_backend.model.entity.CardCombination;
import com.zhaojunan.paoyao_backend.model.enumeration.CombinationType;

import java.util.List;

import static com.zhaojunan.paoyao_backend.bot.Move.*;

/**
 * Expert's imagination: given a guess at everyone's cards, plays the game out with quick, sensible moves
 * for all four and reports who wins. Averaged over many guesses this shows how a choice tends to turn out.
 */
final class Lookahead {

    private static final HandPlanner PLANNER = new HandPlanner(.3);

    /** Plans repeat constantly between play-outs, so remember them (hand packed into 60 bits). */
    private static final class Memo {
        final long[] key = new long[1 << 16];
        final double[] cost = new double[1 << 16];
        final int[] plays = new int[1 << 16];
    }
    private static final ThreadLocal<Memo> MEMO = ThreadLocal.withInitial(Memo::new);

    private final Memo memo = MEMO.get();
    private int found; // slot of the last looked-up plan

    private final int[][] hands = new int[4][];
    private final int[] left = new int[4];
    private final int[] score = new int[2]; // [us, them]
    private CardCombination table;
    private int holder, points, firstOut, turn, passes;

    /** @return 1 if our team wins, 0 if not */
    int playOut(BotView v, int[][] world, Move first) {
        for (int s = 0; s < 4; s++) hands[s] = (s == 0 ? v.hand() : world[s]).clone();
        for (int s = 0; s < 4; s++) left[s] = BotBrain.sum(hands[s]);
        table = v.table(); holder = v.holder(); points = v.tablePoints();
        score[0] = v.ourScore(); score[1] = v.theirScore();
        firstOut = v.firstOut(); turn = 0;
        // Everyone after the holder and before us has already passed
        passes = 0;
        if (holder >= 0) for (int s = (holder + 1) % 4; s != 0; s = (s + 1) % 4) if (left[s] > 0) passes++;

        int winner = act(first);
        for (int i = 0; winner < 0 && i < 400; i++) winner = act(quick());
        return winner == 0 ? 1 : 0;
    }

    /** Applies a play or pass by the player whose turn it is. @return winning team, or -1 */
    private int act(Move m) {
        int team = turn % 2;
        if (m == null) {
            passes++;
            int active = 0;
            for (int n : left) if (n > 0) active++;
            if (passes >= active - (left[holder] > 0 ? 1 : 0)) {
                int t = holder % 2;
                score[t] += points;
                if (score[t] >= 140 || (firstOut >= 0 && firstOut % 2 == t && score[t] >= 90)) return t;
                turn = left[holder] > 0 ? holder : (holder + 2) % 4;
                table = null; holder = -1; points = 0; passes = 0;
                return -1;
            }
        } else {
            for (int r = 0; r < RANKS; r++) hands[turn][r] -= m.used[r];
            left[turn] -= m.size;
            table = m.combo; holder = turn; points += m.points; passes = 0;
            if (left[turn] == 0) {
                if (firstOut < 0) { firstOut = turn; if (score[team] >= 90) return team; }
                if (left[(turn + 2) % 4] == 0) return team;
            }
        }
        do turn = (turn + 1) % 4; while (left[turn] == 0);
        return -1;
    }

    private double cost(int[] n) {
        long k = 1;
        for (int r = 0; r < RANKS; r++) k = k << 4 | n[r];
        int slot = (int) ((k * 0x9E3779B97F4A7C15L) >>> 48);
        if (memo.key[slot] != k) {
            HandPlanner.Plan p = PLANNER.plan(n);
            memo.key[slot] = k; memo.cost[slot] = p.cost(); memo.plays[slot] = p.plays();
        }
        found = slot;
        return memo.cost[slot];
    }

    private Move quick() {
        int me = turn, team = me % 2, next = (me + 1) % 4, prev = (me + 3) % 4, mate = (me + 2) % 4;
        int[] n = hands[me];
        List<Move> moves = Move.legal(n, table);
        if (moves.isEmpty()) return null;
        boolean onMate = holder == mate;
        int close = Math.min(left[next] == 0 ? 99 : left[next], left[prev] == 0 ? 99 : left[prev]);
        boolean theyWin = score[1 - team] + points >= (firstOut >= 0 && firstOut % 2 != team ? 90 : 140);
        boolean weWin = score[team] + points >= (firstOut >= 0 && firstOut % 2 == team ? 90 : 140);

        double now = cost(n), bestScore = table == null ? -1e9 : 0;
        Move best = null;
        for (Move m : moves) {
            if (m.size == left[me]) {
                // Going out: always good, unless it merely wastes a bomb on the teammate's safe round
                return m;
            }
            if (onMate && m.isBomb()) continue;
            for (int r = 0; r < RANKS; r++) n[r] -= m.used[r];
            double s = now - cost(n);
            int plays = memo.plays[found];
            for (int r = 0; r < RANKS; r++) n[r] += m.used[r];

            double hold = m.isBomb() ? Math.min(.95, .12 + .13 * m.combo.getBombTier() + .012 * (m.strength() % 100))
                    : m.type() == CombinationType.SINGLE || m.type() == CombinationType.PAIR ? .05 + .6 * m.strength() / 14.0 : .5;
            if (plays == 1) s += hold * 1.5;
            if (table == null) {
                if (m.type() == CombinationType.SINGLE_STRAIGHT || m.type() == CombinationType.DOUBLE_STRAIGHT) s += .35;
                s -= .03 * m.points * (1 - hold);
                if (close == 1 && m.type() == CombinationType.SINGLE) s -= 1.5 * (1 - hold);
                if (close == 2 && m.type() == CombinationType.PAIR) s -= (1 - hold);
                if (left[mate] == 1 && m.type() == CombinationType.SINGLE) s += .8 * (1 - m.strength() / 14.0);
            } else if (onMate) {
                s -= .35 + (table.isBomb() ? 1 : .05 * table.getStrength());
                if (left[next] > 0 && left[next] <= 2 && m.size == left[next]) s += hold;
            } else {
                s += hold * (.4 + .06 * points) + (close <= 2 ? .6 * hold : 0);
                if (theyWin || weWin) s += 4 * hold;
            }
            if (s > bestScore) { bestScore = s; best = m; }
        }
        return best;
    }
}
