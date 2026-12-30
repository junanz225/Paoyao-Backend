package com.zhaojunan.paoyao_backend.bot;

import com.zhaojunan.paoyao_backend.game.CombinationComparator;
import com.zhaojunan.paoyao_backend.model.entity.Card;
import com.zhaojunan.paoyao_backend.model.entity.CardCombination;
import com.zhaojunan.paoyao_backend.model.enumeration.CombinationType;

import java.util.ArrayList;
import java.util.List;

import static com.zhaojunan.paoyao_backend.model.enumeration.CombinationType.*;

/**
 * A play described by ranks only (suits don't matter in Paoyao).
 * Rank index = Card.getStrength(): 0 = "4" ... 9 = K, 10 = A, 11 = "2", 12 = "3", 13/14 = black/red joker.
 */
public final class Move {

    public static final int RANKS = 15;
    static final int FOUR = 0, ACE = 10, BLACK = 13, RED = 14;
    static final int[] POINTS = {0, 5, 0, 0, 0, 0, 10, 0, 0, 10, 0, 0, 0, 0, 0};

    final int[] used;
    final int size;
    final int points;
    final CardCombination combo; // only type/strength/length are meaningful; it holds no cards

    private Move(CombinationType type, int[] used, int strength) {
        this.used = used;
        int n = 0, p = 0;
        for (int r = 0; r < RANKS; r++) { n += used[r]; p += used[r] * POINTS[r]; }
        size = n;
        points = p;
        combo = new CardCombination(type, List.of(), strength, n);
    }

    boolean isBomb() { return combo.isBomb(); }
    int strength() { return combo.getStrength(); }
    CombinationType type() { return combo.getType(); }
    boolean beats(CardCombination table) { return CombinationComparator.beats(table, combo); }

    /** Picks real cards from a hand for this play. */
    public List<Card> toCards(List<Card> hand) {
        int[] need = used.clone();
        List<Card> out = new ArrayList<>();
        for (Card c : hand) if (need[c.getStrength()] > 0) { need[c.getStrength()]--; out.add(c); }
        return out;
    }

    public static int[] countRanks(List<Card> cards) {
        int[] n = new int[RANKS];
        for (Card c : cards) n[c.getStrength()]++;
        return n;
    }

    private static int[] ranks(int from, int to, int copies) {
        int[] u = new int[RANKS];
        for (int r = from; r <= to; r++) u[r] = copies;
        return u;
    }

    static int bombStrength(int tier, int within) { return tier * CardCombination.BOMB_TIER_SCALE + within; }
    static int jokerTier(int black, int red) { return (3 * black + 5 * red + 1) / 2; }

    // Every possible play, created once: the bots look at millions of them
    private static final Move[] SINGLES = new Move[RANKS], PAIRS = new Move[BLACK], ROCKETS = new Move[9];
    private static final Move[][] BOMBS = new Move[BLACK][9], JOKERS = new Move[3][3];
    private static final Move[][][] RUNS = new Move[3][ACE + 1][ACE + 1];

    static {
        for (int r = 0; r < RANKS; r++) SINGLES[r] = new Move(SINGLE, ranks(r, r, 1), r);
        for (int r = 0; r < BLACK; r++) {
            PAIRS[r] = new Move(PAIR, ranks(r, r, 2), r);
            for (int k = 3; k <= 8; k++) BOMBS[r][k] = new Move(BOMB, ranks(r, r, k), bombStrength(k, r));
        }
        for (int copies = 1; copies <= 2; copies++)
            for (int a = 0; a <= ACE; a++)
                for (int b = a + 2; b <= ACE; b++)
                    RUNS[copies][a][b] = new Move(copies == 1 ? SINGLE_STRAIGHT : DOUBLE_STRAIGHT, ranks(a, b, copies), b);
        for (int b = 0; b <= 2; b++)
            for (int r = 0; r <= 2; r++)
                if (b + r >= 2) {
                    int[] u = new int[RANKS]; u[BLACK] = b; u[RED] = r;
                    JOKERS[b][r] = new Move(JOKER_BOMB, u, bombStrength(jokerTier(b, r), CardCombination.JOKER_BOMB_WITHIN_TIER));
                }
        for (int f = 2; f <= 8; f++) {
            int[] u = new int[RANKS]; u[ACE] = 1; u[FOUR] = f;
            ROCKETS[f] = new Move(ROCKET, u, bombStrength(2 * f, CardCombination.ROCKET_WITHIN_TIER));
        }
    }

    /** Every distinct play in the hand that is legal on this table (null = leading). */
    static List<Move> legal(int[] n, CardCombination table) {
        List<Move> all = new ArrayList<>(32);
        CombinationType t = table == null ? null : table.getType();
        if (t == null || t == SINGLE)
            for (int r = 0; r < RANKS; r++) if (n[r] >= 1) add(all, SINGLES[r], table);
        if (t == null || t == PAIR)
            for (int r = 0; r < BLACK; r++) if (n[r] >= 2) add(all, PAIRS[r], table);
        if (t == null || t == SINGLE_STRAIGHT || t == DOUBLE_STRAIGHT)
            for (int copies = 1; copies <= 2; copies++)
                for (int a = 0; a <= ACE - 2; a++)
                    for (int b = a; b <= ACE && n[b] >= copies; b++)
                        if (b - a >= 2) add(all, RUNS[copies][a][b], table);
        for (int r = 0; r < BLACK; r++)
            for (int k = 3; k <= n[r]; k++) add(all, BOMBS[r][k], table);
        for (int b = 0; b <= n[BLACK]; b++)
            for (int r = 0; r <= n[RED]; r++)
                if (b + r >= 2) add(all, JOKERS[b][r], table);
        if (n[ACE] >= 1)
            for (int f = 2; f <= n[FOUR]; f++) add(all, ROCKETS[f], table);
        return all;
    }

    private static void add(List<Move> all, Move m, CardCombination table) {
        if (m.beats(table)) all.add(m);
    }
}
