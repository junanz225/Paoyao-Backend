package com.zhaojunan.paoyao_backend.bot;

import com.zhaojunan.paoyao_backend.model.entity.CardCombination;

import java.util.*;

/**
 * The situations from the strategy guide: prints how often a bot picks each play (200 tries), and whether
 * the expected one is the favourite. Cards: 4..9 T J Q K A 2 3, b/r = jokers. Seats: 1 next, 2 mate, 3 previous.
 */
public class BotExamples {

    static int failed = 0;

    static CardCombination combo(String s) {
        if (s == null) return null;
        int[] n = BotBrain.parse(s);
        return Move.legal(n, null).stream().filter(m -> m.size == s.length()).findFirst().orElseThrow().combo;
    }

    static String sorted(String s) {
        if (s.equals("pass")) return s;
        String order = "456789TJQKA23br";
        String body = s.replace("!", "").chars().mapToObj(c -> "" + (char) c).sorted(Comparator.comparingInt(order::indexOf))
                .reduce("", String::concat);
        return (s.startsWith("!") ? "!" : "") + body;
    }

    static BotView.Event ev(int seat, String play, String table, int points) {
        return new BotView.Event(seat, combo(play), play == null ? null : BotBrain.parse(play), combo(table), points);
    }

    static void check(String label, BotLevel level, String expected, String hand, int[] others, String table, int holder,
                      int points, int us, int them, int firstOut, BotView.Event... past) {
        List<BotView.Event> h = new ArrayList<>(List.of(past));
        if (table != null) h.add(ev(holder, table, null, 0));
        BotView v = new BotView(BotBrain.parse(hand), new int[]{hand.length(), others[0], others[1], others[2]},
                combo(table), holder, points, us, them, firstOut, h);
        Map<String, Integer> n = new HashMap<>();
        for (int i = 0; i < 200; i++) n.merge(BotBrain.name(new BotBrain(level, new Random(i)).choose(v)), 1, Integer::sum);
        List<Map.Entry<String, Integer>> top = n.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(4).toList();
        expected = String.join("|", Arrays.stream(expected.split("\\|")).map(BotExamples::sorted).toList());
        boolean ok = Arrays.asList(expected.split("\\|")).contains(top.get(0).getKey());
        if (expected.startsWith("!")) ok = !top.get(0).getKey().equals(expected.substring(1));
        if (!ok) failed++;
        System.out.printf("%s %-52s %-8s want %-18s got %s%n", ok ? "ok  " : "MISS", label, level, expected, top);
        if (!ok) new BotBrain(level, new Random(1)).explain(v).stream().limit(5).forEach(s -> System.out.println("        " + s));
    }

    public static void main(String[] a) {
        BotLevel R = BotLevel.REGULAR, E = BotLevel.EXPERT;
        int[] mid = {14, 14, 14};
        check("3 dilemma bomb at 35", E, "A44", "QQQ7777A4468J2", mid, "TTT", 3, 35, 30, 30, -1);
        for (BotLevel l : new BotLevel[]{R, E}) {
            check("5 fewest plays (one-on-one lead)", l, "567|678", "566778", new int[]{9, 9, 9}, null, -1, 0, 30, 30, -1);
            check("6 win cheaply", l, "777", "777999QQQ68J", mid, "666", 3, 10, 30, 30, -1);
            check("8 lead small", l, "5|6|55|66", "5669JK23", mid, null, -1, 0, 30, 30, -1);
            check("9 endgame, lead big", l, "Q", "6Q", new int[]{1, 0, 0}, null, -1, 0, 60, 60, 2);
            check("17 long pointless straight", l, "6789TJQ|6789", "6789JQ2TT", mid, null, -1, 0, 30, 30, -1);
            check("19 only bombs, short of points: slow down", l, "7|77|Q|QQ", "777QQQJJJJA44", mid, null, -1, 0, 30, 30, -1);
            check("19 only bombs, 100 points: rush", l, "777|QQQ|JJJJ", "777QQQJJJJA44", mid, null, -1, 0, 100, 30, -1);
            check("25 A44 for 30 points", l, "A44", "A44689JQ2", mid, "KKK", 3, 30, 30, 30, -1);
            check("25 not A44 for 0 points", l, "pass", "A44689J", mid, "JJJ", 3, 0, 30, 30, -1);
        }
        check("11 out first with 60: fight for 30", E, "A444", "A444689JQ", new int[]{8, 9, 0}, "KKK", 1, 30, 40, 60, 3);
        check("12 don't feed KKKK at 100", E, "!KKKK", "KKKK79", new int[]{5, 0, 0}, null, -1, 0, 20, 100, 2);
        check("15 split the big rocket", E, "A44|A444", "AA4444468J2", mid, "TTT", 3, 35, 30, 30, -1);
        check("15 whole rocket against three jokers", E, "A44444", "AA4444468J2", mid, "rrb", 3, 65, 30, 30, -1);
        check("19 let a bomb-only opponent go", E, "pass", "889TTJQQQK2A999", mid, "777", 3, 0, 40, 30, -1);
        check("20 split QQQ for the straight", E, "JJQQKKAA", "JJQQQKKAA", mid, null, -1, 0, 30, 30, -1);
        check("20 think twice with QQQQ", E, "!JJQQKKAA", "JJQQQQKKAA5567", mid, null, -1, 0, 30, 30, -1);
        check("20 just JJ on 99", E, "JJ", "JJQQQKKAA", mid, "99", 3, 0, 30, 30, -1);
        check("21 block with the 2", E, "2", "62", new int[]{1, 2, 0}, "4", 2, 0, 60, 60, 3);
        check("10 lead what she passes on", E, "99", "899", new int[]{2, 0, 0}, null, -1, 0, 60, 60, 2,
                ev(1, null, "66", 0), ev(1, null, "77", 0), ev(1, null, "88", 0), ev(1, "J", "9", 0));
        check("22 weak: don't add points to their round", E, "pass", "KKK5688", mid, "777", 3, 20, 30, 30, -1,
                ev(3, "A44", "KKK", 30));
        for (BotLevel l : new BotLevel[]{R, E}) { // with the clue, a small rocket is enough
            check("23 no clue: which rocket for 45 points?", l, "A44|A444", "AA4444479J68", mid, "QQQQ", 3, 45, 30, 30, -1);
            check("23 both passed on 60 against A44", l, "A44", "AA4444479J68", mid, "QQQQ", 3, 45, 30, 30, -1,
                    ev(1, null, "A44", 60), ev(3, null, "A44", 60));
        }
        for (BotLevel l : new BotLevel[]{R, E}) {
            check("7 KKKK on pairs worth 40, rocket behind it", l, "KKKK", "AAAKKKK4444679J", mid, "KK", 3, 40, 30, 30, -1, ev(2, "TT", null, 0));
            check("7 KKKK on pairs worth 40, wins the game", l, "KKKK", "AAKKKK679J", mid, "KK", 3, 40, 70, 30, -1, ev(2, "TT", null, 0));
            check("7 nothing behind it: AA is enough", l, "AA", "AAKKKK679J", mid, "KK", 3, 40, 30, 30, -1, ev(2, "TT", null, 0));
            check("7 but not onto pairs worth nothing", l, "!KKKK", "AAKKKK679J", mid, "QQ", 3, 0, 30, 30, -1);
            check("28 no 6666 on a 4", l, "!6666", "66665789JQ2", mid, "4", 3, 0, 30, 30, -1);
            check("28 no 77777 on 99", l, "!77777", "777775689JJK2", mid, "99", 3, 0, 30, 30, -1);
            check("29 follow with the smallest", l, "6", "69QA2", mid, "4", 3, 0, 30, 30, -1);
            check("29 follow pairs with the smallest", l, "66", "6699QQ2", mid, "55", 3, 10, 30, 30, -1);
        }
        check("7 strong teammate: add points before a bomb locks us out", E, "KKKK", "AAKKKK679J", mid, "KK", 3, 40, 30, 30, -1,
                ev(2, "QQQQ", "KKK", 30), ev(2, "99999", "A44", 20), ev(2, "TT", null, 0));
        for (BotLevel l : new BotLevel[]{R, E}) {
            check("30 at 135 points, just take any 5", l, "777", "77768JQ2", mid, "KK", 3, 20, 135, 60, -1);
            check("30 at 30 points, no need to", l, "pass|777", "77768JQ2", mid, "KK", 3, 0, 30, 60, -1);
        }
        BotView.Event[] noJokers = {ev(1, "rrbb", null, 0)};
        int[] few = {5, 5, 5};
        check("27 split 3333 when only singles are left", E, "3", "333356", few, "A", 3, 10, 60, 60, -1, noJokers);
        check("27 early on, don't throw 3333 at a single", E, "!3333", "33335679JQK", mid, "A", 3, 0, 30, 30, -1);
        System.out.println(failed + " missed");
    }
}
