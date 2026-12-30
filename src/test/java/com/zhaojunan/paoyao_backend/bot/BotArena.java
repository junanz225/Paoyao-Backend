package com.zhaojunan.paoyao_backend.bot;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.zhaojunan.paoyao_backend.game.GameManager;
import com.zhaojunan.paoyao_backend.game.GameRoom;
import com.zhaojunan.paoyao_backend.model.entity.Player;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.IntStream;

/** Plays bot teams against each other through the real game engine. Args: [games per pairing]. See CLAUDE.md. */
public class BotArena {

    record Result(boolean aWon, String reason, int moves, int bluffs, int paidOff, long nanos) {}

    public static void main(String[] args) {
        ((Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).setLevel(Level.ERROR);
        int games = args.length > 0 ? Integer.parseInt(args[0]) : 1000;
        if (args.length > 1) { run(BotLevel.EXPERT, BotLevel.REGULAR, games); return; }
        run(BotLevel.REGULAR, BotLevel.BEGINNER, games);
        run(BotLevel.EXPERT, BotLevel.REGULAR, games);
        run(BotLevel.EXPERT, BotLevel.BEGINNER, games);
    }

    static void run(BotLevel a, BotLevel b, int games) {
        // Teams swap seats every other game, so leading first gives nobody an edge
        Result[] all = IntStream.range(0, games).parallel().mapToObj(i -> play(a, b, i % 2)).toArray(Result[]::new);
        long wins = Arrays.stream(all).filter(Result::aWon).count();
        Map<String, Integer> reasons = new TreeMap<>();
        for (Result r : all) reasons.merge((r.aWon ? a : b) + " " + r.reason, 1, Integer::sum);
        System.out.printf("%s vs %s: %.1f%% of %d (+-%.1f) | %.0f moves, max %d | %.2f ms/move | bluffs %d, won a bigger round later %d | %s%n", a, b,
                100.0 * wins / games, games, 100 * 1.96 * Math.sqrt(.25 / games), Arrays.stream(all).mapToInt(Result::moves).average().orElse(0),
                Arrays.stream(all).mapToInt(Result::moves).max().orElse(0),
                Arrays.stream(all).mapToLong(Result::nanos).sum() / 1e6 / Arrays.stream(all).mapToInt(Result::moves).sum(),
                Arrays.stream(all).mapToInt(Result::bluffs).sum(),
                Arrays.stream(all).mapToInt(Result::paidOff).sum(), reasons);
    }

    static Result play(BotLevel a, BotLevel b, int aTeam) {
        GameManager gm = new GameManager();
        GameRoom room = gm.getRoom();
        for (int s = 0; s < 4; s++) room.addBot(s, s % 2 == aTeam ? a : b);
        room.startGame(0);
        long t = System.nanoTime();
        int moves = 0, paid = 0;
        Map<UUID, Integer> hidden = new HashMap<>(); // who bluffed, and for how many points
        while (!room.isGameOver()) {
            if (++moves > 2000) throw new IllegalStateException("stuck game");
            Player p = room.getCurrentPlayer();
            int before = p.getBot().bluffs(), points = room.getTablePoints();
            gm.playBotTurn(p); // an illegal move throws
            if (p.getBot().bluffs() > before) hidden.put(p.getId(), points);
            // What the round was worth is gone from the table once it's won, so look at the pot while it is ours
            UUID winner = room.consumeRoundWinnerId();
            if (winner != null && points > hidden.getOrDefault(winner, 999)) { hidden.remove(winner); paid++; }
        }
        return new Result(room.getWinningTeam() == aTeam, room.getWinReason().toString(), moves,
                gm.getPlayers().stream().map(Player::getBot).mapToInt(BotBrain::bluffs).sum(), paid, System.nanoTime() - t);
    }
}
