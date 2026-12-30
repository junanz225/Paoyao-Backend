package com.zhaojunan.paoyao_backend.bot;

import com.zhaojunan.paoyao_backend.model.entity.CardCombination;
import com.zhaojunan.paoyao_backend.model.enumeration.CombinationType;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static com.zhaojunan.paoyao_backend.bot.Move.*;

/**
 * Chooses a play by weighing the hand, the round, the score and the people. The numbers in the
 * comments refer to the strategy guide in the Paoyao project (claude/paoyao-strategy.md).
 * Nothing here is a hard rule: every strategy only moves the score of a play up or down.
 */
public final class BotBrain {

    private static final double POINT = .03;      // value of a point; makes A44 worth ~20-30 points (25)
    private static final double WIN = 20;         // the game itself
    private static final double LEAD = .45;       // value of starting the next round
    private static final int WORLDS = 24;
    private static final int OPTIONS = 5, DEALS = 100;
    private static final double JUDGEMENT = .14; // how much the strategies count next to the look-ahead

    private static final HandPlanner CALM = new HandPlanner(.08), NORMAL = new HandPlanner(.3), RUSH = new HandPlanner(.8);

    private final BotLevel level;
    private final boolean expert;
    private final Random rnd;

    // Set per decision
    private BotView v;
    private HandPlanner planner;
    private int[][][] worlds;                     // [world][seat][rank]
    private final double[] bombCap = new double[4];  // (23) strength each player seems unable to beat
    private final double[][] follow = new double[4][4]; // (10) how readily they follow singles/pairs/straights
    private final double[] nerve = new double[4]; // (24) recent bombing vs passing
    private final boolean[] bombsOnly = new boolean[4]; // (19) started a round with a bomb

    private int bluffs; // (26) at most one per game

    public BotBrain(BotLevel level, Random rnd) {
        this.level = level;
        this.expert = level == BotLevel.EXPERT;
        this.rnd = rnd;
    }

    public int bluffs() { return bluffs; }

    /** @return the play, or null to pass (never null when leading) */
    public Move choose(BotView view) {
        List<Move> moves = Move.legal(view.hand(), view.table());
        if (moves.isEmpty()) return null;
        if (level == BotLevel.BEGINNER) return beginner(view, moves);

        v = view;
        read();
        planner = pace();
        worlds = imagine(WORLDS);

        double now = planner.plan(v.hand()).cost();
        List<Option> options = new ArrayList<>();
        if (v.table() != null) options.add(new Option(null, scorePass() + noise()));
        for (Move m : moves) options.add(new Option(m, score(m, now) + noise()));
        options.sort((a, b) -> Double.compare(b.score, a.score));
        Move best = (expert ? lookAhead(options) : options.get(0)).move;
        if (best != null && bluff(best)) { bluffs++; return null; }
        return best;
    }

    private record Option(Move move, double score) {}

    /** Plays the most promising options out in many imagined deals, the same ones for each option. */
    private Option lookAhead(List<Option> options) {
        List<Option> top = options.subList(0, Math.min(OPTIONS, options.size()));
        if (top.size() == 1) return top.get(0);
        Lookahead ahead = new Lookahead();
        Option best = null;
        double bestScore = -1e9;
        int[][][] deals = imagine(DEALS);
        for (Option o : top) {
            double wins = 0;
            for (int[][] w : deals) wins += ahead.playOut(v, w, o.move);
            double s = wins / DEALS + JUDGEMENT * Math.max(-3, o.score - top.get(0).score);
            if (s > bestScore) { bestScore = s; best = o; }
        }
        return best;
    }

    /** Near-equal choices vary, so bots aren't predictable. */
    private double noise() { return rnd.nextGaussian() * (expert ? .02 : .06); }

    // ------------------------------------------------------------------ beginner

    /** Common sense only: lead small (8), win cheaply (6), sometimes add points or bomb (7). */
    private Move beginner(BotView view, List<Move> moves) {
        boolean lead = view.table() == null, partner = view.holder() == 2;
        Move best = null;
        double bestScore = lead ? -1e9 : partner ? .55 : .1;
        for (Move m : moves) {
            if (m.size == sum(view.hand())) return m;
            double s = -m.strength() / 14.0 + rnd.nextDouble() * .35;
            if (m.isBomb()) {
                s = -m.combo.getBombTier() * .5 - m.strength() % 100 / 28.0 + rnd.nextDouble() * .5;
                s += lead ? -1 : partner ? -3 : (view.tablePoints() + m.points * .3) / 10.0;
            } else {
                s += lead ? m.size * .12 : .8;
                for (int r = 0; r < RANKS; r++)
                    if (m.used[r] > 0 && view.hand()[r] >= 3) s -= .5; // don't break bombs up carelessly
                    else if (m.used[r] == 1 && view.hand()[r] == 2) s -= .15;
            }
            if (s > bestScore) { bestScore = s; best = m; }
        }
        return best;
    }

    // ------------------------------------------------------------------ reading the table

    private static int kind(CombinationType t) {
        return switch (t) { case SINGLE -> 0; case PAIR -> 1; case SINGLE_STRAIGHT, DOUBLE_STRAIGHT -> 2; default -> 3; };
    }

    private void read() {
        for (int s = 0; s < 4; s++) {
            bombCap[s] = 1e9; nerve[s] = 0; bombsOnly[s] = false;
            java.util.Arrays.fill(follow[s], 1);
        }
        for (BotView.Event e : v.history()) {
            int s = e.seat();
            nerve[s] *= .85;                                  // strength shifts during the game (24)
            if (e.play() == null) {
                nerve[s] -= .06;
                boolean onEnemy = e.table() != null;
                if (onEnemy && e.points() >= 40 && e.table().isBomb())  // passed on a big round (23)
                    bombCap[s] = Math.min(bombCap[s], e.table().getStrength());
                if (expert && onEnemy && !e.table().isBomb() && e.table().getStrength() <= 9)
                    follow[s][kind(e.table().getType())] *= .75;       // passes this shape a lot (10)
            } else {
                if (e.play().isBomb()) {
                    nerve[s] += .12;
                    if (e.play().getStrength() > bombCap[s]) bombCap[s] = 1e9; // fooled us: forget the guess (26)
                    if (e.table() == null) bombsOnly[s] = true;
                } else {
                    follow[s][kind(e.play().getType())] = Math.min(1, follow[s][kind(e.play().getType())] * 1.3);
                    bombsOnly[s] = false;
                }
            }
        }
    }

    /** What do we need: hurry out, or stay in and collect points? (19, 22) */
    private HandPlanner pace() {
        boolean partnerOut = v.cardsLeft()[2] == 0;
        if (partnerOut || (v.firstOut() < 0 && v.ourScore() >= 90)) return RUSH;      // going out wins the game
        HandPlanner.Plan p = NORMAL.plan(v.hand());
        boolean mostlyBombs = p.cost() < 0;
        boolean enemyClose = Math.min(left(1), left(3)) <= 5;
        if (mostlyBombs && !enemyClose && v.ourScore() < 90) return CALM;
        return NORMAL;
    }

    private int left(int seat) { return v.cardsLeft()[seat] == 0 ? 99 : v.cardsLeft()[seat]; }
    private boolean in(int seat) { return v.cardsLeft()[seat] > 0; }

    /**
     * Deals the unseen cards at random. "Unseen" follows each level's memory: Regular only discounts what
     * is on the table now, Expert also remembers 4s, jokers and point cards (13). Everything else that was
     * played is forgotten on purpose, to stay beatable.
     */
    private int[][][] imagine(int count) {
        int[] unseen = new int[RANKS];
        for (int r = 0; r < RANKS; r++) unseen[r] = (r >= BLACK ? 2 : 8) - v.hand()[r];
        for (int i = v.history().size() - 1, round = 0; i >= 0; i--) {
            BotView.Event e = v.history().get(i);
            if (e.play() == null) continue;
            boolean onTable = round == 0 && v.table() != null;
            for (int r = 0; r < RANKS; r++)
                if (onTable || (expert && (r == FOUR || r >= BLACK || POINTS[r] > 0))) unseen[r] -= e.cards()[r];
            if (e.table() == null) round++;
        }
        int total = 0;
        for (int x : unseen) total += x;
        int[] deck = new int[total];
        for (int r = 0, i = 0; r < RANKS; r++) for (int k = 0; k < unseen[r]; k++) deck[i++] = r;

        int[][][] out = new int[count][4][RANKS];
        for (int[][] w : out) {
            int i = 0;
            for (int s = 1; s < 4; s++) {
                int early = i;
                for (int k = 0; k < v.cardsLeft()[s] && i < total; k++, i++) {
                    int j = i + rnd.nextInt(total - i), c = deck[j];
                    deck[j] = deck[i]; deck[i] = c;
                    w[s][c]++;
                }
                if (expert && i - early >= 3 && i - early <= 9 && rnd.nextDouble() < .35) savedBomb(w[s], unseen);
                if (bombCap[s] < 1e9 && rnd.nextDouble() < .6) withoutBigBombs(w[s], (int) bombCap[s]);
            }
        }
        return out;
    }

    /** Players tend to keep bombs until late, so short hands hold them more often than chance (12, 24). */
    private void savedBomb(int[] n, int[] unseen) {
        int r = rnd.nextInt(BLACK);
        int size = r == FOUR ? 2 : 3 + rnd.nextInt(2);
        if (unseen[r] < size || sum(n) < size + (r == FOUR ? 1 : 0)) return;
        int need = size - n[r];
        if (r == FOUR && n[ACE] == 0) { if (unseen[ACE] == 0) return; n[ACE]++; need++; n[r]--; }
        if (need <= 0) return;
        n[r] += need;
        for (int k = 0; need > 0 && k < 200; k++) {
            int x = rnd.nextInt(RANKS);
            if (x != r && !(r == FOUR && x == ACE) && n[x] > 0) { n[x]--; need--; }
        }
    }

    /** They let a big round go, so most of the time assume they had nothing above that (23). */
    private void withoutBigBombs(int[] n, int cap) {
        while (n[ACE] > 0 && n[FOUR] >= 2 && bombStrength(2 * n[FOUR], 14) > cap) swapOut(n, FOUR);
        while (n[BLACK] + n[RED] >= 2 && bombStrength(jokerTier(n[BLACK], n[RED]), 13) > cap) swapOut(n, n[RED] > 0 ? RED : BLACK);
        for (int r = 0; r < BLACK; r++) while (n[r] >= 3 && bombStrength(n[r], r) > cap) swapOut(n, r);
    }

    /** Turns one card into a harmless one. */
    private void swapOut(int[] n, int r) {
        n[r]--;
        int x = FOUR + 1 + rnd.nextInt(ACE - 1);
        for (int k = 0; k < 12 && (x == r || n[x] >= 2); k++) x = FOUR + 1 + rnd.nextInt(ACE - 1);
        n[x]++;
    }

    // ------------------------------------------------------------------ other players' likely answers

    /** Chance that this player, holding these cards, beats `t` with `points` at stake. */
    private double answers(int seat, int[] n, CardCombination t, int points, double danger) {
        double normal = 0;
        if (!t.isBomb()) {
            int s = t.getStrength();
            switch (t.getType()) {
                case SINGLE -> { for (int r = s + 1; r < RANKS; r++) if (n[r] > 0) normal = Math.max(normal, n[r] <= 2 ? .85 : .3); }
                case PAIR -> { for (int r = s + 1; r < BLACK; r++) if (n[r] >= 2) normal = Math.max(normal, n[r] == 2 ? .85 : .3); }
                default -> {
                    int copies = t.getType() == CombinationType.DOUBLE_STRAIGHT ? 2 : 1, span = t.getRankSpan();
                    for (int top = s + 1; top <= ACE; top++) {
                        boolean ok = true;
                        for (int r = top - span + 1; r <= top && ok; r++) ok = n[r] >= copies;
                        if (ok) normal = .75;
                    }
                }
            }
            normal *= follow[seat][kind(t.getType())];
        }
        int floor = t.isBomb() ? t.getStrength() : t.getType() == CombinationType.DOUBLE_STRAIGHT ? 400 : 0;
        double bomb = 0;
        for (int r = 0; r < BLACK; r++) if (n[r] >= 3) bomb = Math.max(bomb, uses(seat, bombStrength(n[r], r), floor, points, danger));
        if (n[BLACK] + n[RED] >= 2) bomb = Math.max(bomb, uses(seat, bombStrength(jokerTier(n[BLACK], n[RED]), 13), floor, points, danger));
        if (n[ACE] > 0 && n[FOUR] >= 2) bomb = Math.max(bomb, uses(seat, bombStrength(2 * n[FOUR], 14), floor, points, danger));
        return 1 - (1 - normal) * (1 - bomb);
    }

    private double uses(int seat, int strength, int floor, int points, double danger) {
        if (strength <= floor) return 0;
        double x = 2 * POINT * points * .8 + danger + nerve[seat] - HandPlanner.bombValue(strength);
        double p = 1 / (1 + Math.exp(-x / .25));
        return strength > bombCap[seat] ? p * .4 : p; // probably can't, but never certain (23, 26)
    }

    /** If the whole hand is one play, does it beat `t`? */
    private static boolean goesOut(int[] n, int cards, CardCombination t) {
        for (Move m : Move.legal(n, t)) if (m.size == cards) return true;
        return false;
    }

    private double chanceOut(int seat, CardCombination t) {
        int cards = v.cardsLeft()[seat];
        if (cards == 0 || cards > 6) return 0;
        double c = 0;
        for (int[][] w : worlds) if (goesOut(w[seat], cards, t)) c++;
        return c / worlds.length * (cards <= 2 && !t.isBomb() ? follow[seat][kind(t.getType())] : 1);
    }

    // ------------------------------------------------------------------ values

    private double ours(int score) {
        boolean first = v.firstOut() == 0 || v.firstOut() == 2;
        if (score >= 140 || (first && score >= 90)) return WIN;
        return POINT * score * (first ? 1.4 : 1);
    }

    /** Only Expert watches the opponents' 90 and 140 lines (11, 12). */
    private double theirs(int score) {
        boolean first = v.firstOut() == 1 || v.firstOut() == 3;
        if (expert && (score >= 140 || (first && score >= 90))) return WIN;
        return POINT * score * (first && expert ? 1.4 : 1);
    }

    private double worthOut(boolean us) {
        int score = us ? v.ourScore() : v.theirScore();
        boolean mateOut = us ? !in(2) || !in(0) : !in(1) || !in(3);
        if (mateOut) return WIN;
        if (v.firstOut() < 0) return score >= 90 ? WIN : 1.3 + score / 60.0;
        return 1.0;
    }

    /** Expected value of the round's points if we take it with chance p. */
    private double round(double p, int points) {
        return p * (ours(v.ourScore() + points) - ours(v.ourScore()))
                - (1 - p) * (theirs(v.theirScore() + points) - theirs(v.theirScore()));
    }

    // ------------------------------------------------------------------ scoring

    private double score(Move m, double now) {
        int[] rest = v.hand().clone();
        for (int r = 0; r < RANKS; r++) rest[r] -= m.used[r];
        HandPlanner.Plan after = planner.plan(rest);
        boolean out = after.plays() == 0;
        int points = v.tablePoints() + m.points;
        double s = now - after.cost();

        // Will it hold?
        double danger = after.plays() <= 1 ? .8 : after.plays() == 2 ? .3 : 0;
        double feeds = theirs(v.theirScore() + points) >= WIN ? 3 : 0; // they'd spend anything to win the game (12)
        double hold = 0;
        for (int[][] w : worlds) {
            double p = 1;
            for (int e = 1; e <= 3; e += 2) if (in(e)) p *= 1 - answers(e, w[e], m.combo, points, danger + feeds);
            hold += p;
        }
        hold /= worlds.length;

        // Even if beaten, a big bomb of ours or the teammate can still take the round
        double comeback = .1 + .2 * Math.min(1.5, bestBomb(rest, m)) + (in(2) ? .12 + Math.max(0, nerve[2]) * .5 : 0);
        if (in(2) && ours(v.ourScore() + points) >= WIN) comeback = Math.max(comeback, mateRetakes(m, points) * .9); // this round wins the game (30)
        int grows = expert && m.isBomb() ? (int) Math.min(12, points * .35) : 0; // a low bomb invites them to add points (3)
        s += hold * round(1, points) + (1 - hold) * round(comeback, points + grows);

        if (out) {
            s += worthOut(true) + (in(2) ? hold * LEAD : 0);
        } else {
            s += hold * LEAD * Math.min(1, after.plays() / 2.0);
            // One or two plays from going out: winning this round nearly gets us there (9)
            if (after.plays() == 1) s += hold * worthOut(true) * .75;
            else if (after.plays() == 2) s += hold * worthOut(true) * .15;
        }

        // Don't let an opponent slip out over this (4, 21). Regular only sees it one-on-one (9).
        boolean duel = (in(1) ? 1 : 0) + (in(2) ? 1 : 0) + (in(3) ? 1 : 0) == 1;
        if (!(out && worthOut(true) == WIN)) {
            if (expert || duel) for (int e = 1; e <= 3; e += 2) s -= chanceOut(e, m.combo) * worthOut(false) * .9;
            if (expert && !out) s += chanceOut(2, m.combo) * hold * worthOut(true) * .8; // help the teammate out (10)
        }

        if (v.table() == null) s += leading(m, after, points);
        if (ours(v.ourScore() + points) >= WIN) s += 1; // the shortest way to win is on the table: go for it (30)
        if (m.isBomb()) s -= skipped(m) * .45 * Math.max(0, 1 - points / 30.0);
        if (expert) s += position(m) + letThemGo(m, points) + fillThePot(m);
        return s;
    }

    /** Our teammate can still answer after us, so playing now doesn't give up their chance. */
    private double mateRetakes(Move m, int points) {
        double p = 0;
        for (int[][] w : worlds) p += answers(2, w[2], m.combo, points, 0);
        return p / worlds.length;
    }

    /** Value of the best bomb left that could retake the round after `m` (win cheaply and keep the rest, 6). */
    private double bestBomb(int[] rest, Move m) {
        double best = 0;
        for (int r = 0; r < BLACK; r++) if (rest[r] >= 3) best = Math.max(best, retake(bombStrength(rest[r], r), m));
        if (rest[BLACK] + rest[RED] >= 2) best = Math.max(best, retake(bombStrength(jokerTier(rest[BLACK], rest[RED]), 13), m));
        if (rest[ACE] > 0 && rest[FOUR] >= 2) best = Math.max(best, retake(bombStrength(2 * rest[FOUR], 14), m));
        return best;
    }

    private static double retake(int strength, Move m) {
        return m.isBomb() && strength <= m.strength() ? 0 : HandPlanner.bombValue(strength);
    }

    /** How many smaller bombs of the same size would also have done (6). */
    private int skipped(Move m) {
        if (m.type() != CombinationType.BOMB) return 0;
        int tier = m.combo.getBombTier(), n = 0;
        for (int r = 0; r < m.strength() % 100; r++)
            if (v.hand()[r] == tier && (v.table() == null || !v.table().isBomb() || bombStrength(tier, r) > v.table().getStrength())) n++;
        return n;
    }

    private double leading(Move m, HandPlanner.Plan after, int points) {
        CombinationType t = m.type();
        // Straights can almost only be shed by leading them, and pointless ones aren't worth a bomb (16, 17)
        if (t == CombinationType.SINGLE_STRAIGHT || t == CombinationType.DOUBLE_STRAIGHT)
            return .35 + .08 * (m.combo.getRankSpan() - 3) - .01 * points;
        // Only bombs left and no rush: lead a piece of a small one, stay in and catch points (19)
        if (planner == CALM && !m.isBomb() && m.size <= 2 && after.cost() < 0) {
            boolean piece = false;
            for (int r = 0; r < BLACK; r++) {
                if (v.hand()[r] > 0 && v.hand()[r] < 3 && r != ACE && r != FOUR) return 0;
                if (m.used[r] > 0) piece = v.hand()[r] == 3 && POINTS[r] == 0;
            }
            return piece ? 1.6 - .04 * m.strength() : 0; // smallest piece first
        }
        return 0;
    }

    private double scorePass() {
        int holder = v.holder();
        CardCombination t = v.table();
        int points = v.tablePoints();
        double take, s = 0;
        if (holder == 2) {
            // Only the next player can still beat our teammate; the previous one has already answered
            double hold = 1;
            if (in(1)) { hold = 0; for (int[][] w : worlds) hold += 1 - answers(1, w[1], t, points, 0); hold /= worlds.length; }
            take = hold + (1 - hold) * .25;
            s += hold * LEAD * .8;
            if (expert) s -= chanceOut(1, t) * worthOut(false) * .9;
            if (!in(2)) s += hold * LEAD * .3; // nobody beat their last play: we get the wind (21)
            if (expert && left(2) <= 4) s += hold * worthOut(true) * .15;
        } else {
            double mate = 0;
            if (holder == 3 && in(2)) { for (int[][] w : worlds) mate += answers(2, w[2], t, points, 0); mate /= worlds.length; }
            take = mate * .7;
            if (expert && left(holder) <= 3 && !duelOver()) s -= .25 * worthOut(false) * (1 - mate) * (left(holder) == 1 ? 1 : .6);
        }
        return s + round(take, points);
    }

    private boolean duelOver() { return !in(1) && !in(3); }

    /** With a weak hand, spend cards on stopping the next player, not the previous one (1). */
    private double position(Move m) {
        if (v.holder() != 1 && v.holder() != 3) return 0;
        double weak = Math.max(0, Math.min(1, NORMAL.plan(v.hand()).cost() / 6));
        return (v.holder() == 1 ? .12 : -.12) * weak;
    }

    /**
     * Our teammate has shown big bombs and this round is worth fighting for: add a point bomb now, because
     * after an opponent's bomb it may be too late to add it (7).
     */
    private double fillThePot(Move m) {
        if (!m.isBomb() || m.points < 20 || v.table() == null || v.table().isBomb() || v.tablePoints() < 20 || !in(2)) return 0;
        int shown = 0;
        for (BotView.Event e : v.history())
            if (e.seat() == 2 && e.play() != null && e.play().isBomb() && e.play().getBombTier() >= 4) shown++;
        return shown >= 2 ? 1.6 : 0;
    }

    /** An opponent with only bombs left wants a fight; skip it unless there's something to win (19). */
    private double letThemGo(Move m, int points) {
        if (!m.isBomb() || (v.holder() != 1 && v.holder() != 3) || !bombsOnly[v.holder()] || !v.table().isBomb()) return 0;
        boolean matters = points >= 25 || worthOut(false) >= WIN || v.theirScore() >= 60;
        return matters ? 0 : -.35;
    }

    /**
     * Hide a really big bomb and let a round go (26). Only when it pays later: plenty of points still to
     * hunt, or enough strength left to trap them near the end. And only when losing this round is affordable.
     */
    private boolean bluff(Move best) {
        if (!expert || bluffs > 0 || !best.isBomb() || best.combo.getBombTier() < 6) return false;
        if (v.holder() != 1 && v.holder() != 3) return false;
        int points = v.tablePoints();
        if (points < 25 || points > 60 || v.theirScore() + points > 85 || v.firstOut() >= 0) return false;
        if (Math.min(left(1), left(3)) < 10) return false;
        int seen = points;
        for (int r = 0; r < RANKS; r++) seen += v.hand()[r] * POINTS[r];
        boolean hunt = 200 - v.ourScore() - v.theirScore() - seen >= 60;
        int big = 0;
        for (Move m : Move.legal(v.hand(), null)) if (m.isBomb() && m.combo.getBombTier() >= 5) big++;
        boolean trap = big >= 3 && NORMAL.plan(v.hand()).plays() <= 7;
        return (hunt || trap) && rnd.nextDouble() < .1; // rare: not proven to help
    }

    static int sum(int[] n) { int t = 0; for (int x : n) t += x; return t; }

    /** For tuning and checks. */
    List<String> explain(BotView view) {
        List<String> out = new ArrayList<>();
        v = view; read(); planner = pace(); worlds = imagine(WORLDS);
        double now = planner.plan(v.hand()).cost();
        if (expert) { // chance of winning in imagined deals, next to the judgement score
            List<Move> all = new ArrayList<>(Move.legal(v.hand(), v.table()));
            if (v.table() != null) all.add(null);
            Lookahead ahead = new Lookahead();
            int[][][] deals = imagine(3000);
            for (Move m : all) {
                double wins = 0;
                for (int[][] w : deals) wins += ahead.playOut(v, w, m);
                out.add(String.format("%6.2f %s, wins %.1f%%", m == null ? scorePass() : score(m, now), name(m), 100 * wins / deals.length));
            }
            out.sort((a, b) -> Double.compare(Double.parseDouble(b.substring(0, 6).trim()), Double.parseDouble(a.substring(0, 6).trim())));
            return out;
        }
        if (v.table() != null) out.add(String.format("%6.2f pass", scorePass()));
        for (Move m : Move.legal(v.hand(), v.table())) out.add(String.format("%6.2f %s", score(m, now), name(m)));
        out.sort((a, b) -> Double.compare(Double.parseDouble(b.substring(0, 6).trim()), Double.parseDouble(a.substring(0, 6).trim())));
        return out;
    }

    private static final String[] NAMES = {"4", "5", "6", "7", "8", "9", "T", "J", "Q", "K", "A", "2", "3", "b", "r"};

    public static String name(Move m) {
        if (m == null) return "pass";
        StringBuilder b = new StringBuilder();
        for (int r = 0; r < RANKS; r++) b.append(NAMES[r].repeat(m.used[r]));
        return b.toString();
    }

    static int[] parse(String s) {
        int[] n = new int[RANKS];
        for (char c : s.toCharArray()) for (int r = 0; r < RANKS; r++) if (NAMES[r].charAt(0) == c) n[r]++;
        return n;
    }
}
