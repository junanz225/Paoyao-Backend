package com.zhaojunan.paoyao_backend.game;

import com.zhaojunan.paoyao_backend.bot.BotLevel;
import com.zhaojunan.paoyao_backend.bot.BotView;
import com.zhaojunan.paoyao_backend.bot.Move;
import com.zhaojunan.paoyao_backend.exception.GameActionException;
import com.zhaojunan.paoyao_backend.model.entity.Card;
import com.zhaojunan.paoyao_backend.model.entity.CardCombination;
import com.zhaojunan.paoyao_backend.model.entity.Player;
import com.zhaojunan.paoyao_backend.model.enumeration.WinReason;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.socket.WebSocketSession;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Slf4j
public class GameRoom {

    private static final int MAX_PLAYERS = 4;
    private static final int CARDS_PER_PLAYER = 27;

    // Primary store — keyed by stable player ID
    private final Map<UUID, Player> idToPlayer = new LinkedHashMap<>();

    // Lookup index — maps live session → player ID
    private final Map<WebSocketSession, UUID> sessionToId = new HashMap<>();

    private final List<UUID> seatOrder = new ArrayList<>(); // stable turn order

    @Getter @Setter
    private UUID currentPlayerId;

    @Getter @Setter
    private UUID lastPlayedPlayerId;

    @Getter
    private int passCount = 0;

    @Getter
    private UUID roundWinnerId; // set when a round completes; consumed by the handler

    // --- new fields ---
    private final Set<UUID> emptiedPlayers = new HashSet<>();
    private UUID firstEmptiedPlayerId;
    private Integer firstEmptiedTeam; // team of the first player ever to empty their hand

    @Getter
    private boolean gameOver = false;

    @Getter
    private Integer winningTeam;      // 0 or 1

    @Getter
    private WinReason winReason;         // "FIRST_EMPTIER_90" | "SCORE_140" | "DOUBLE_OUT"

    @Getter
    private CardCombination tableCombination; // null = empty table (next player leads)

    @Getter
    private int tablePoints = 0;

    private final Map<Integer, Integer> teamScores = new HashMap<>();

    private boolean gameStarted = false;

    private final Set<UUID> rematchVotes = new HashSet<>();

    private final List<BotView.Event> history = new ArrayList<>(); // seats are absolute here

    @Getter
    private long dealMsPerCard;
    private long dealEndsAt; // epoch ms; nobody may act before this

    // -------------------------------------------------------------------------
    // Player lifecycle
    // -------------------------------------------------------------------------

    /**
     * Seats a new player, or gives a returning one their seat back.
     * @throws GameActionException with a player-facing reason if they can't join
     */
    public synchronized Player join(WebSocketSession session, String name, String clientId) {
        for (Player p : idToPlayer.values()) {
            if (!p.getName().equals(name)) continue;

            if (p.isRealBot()) {
                throw new GameActionException("A bot is already called " + name + ". Pick another name.");
            }
            boolean sameTab = clientId != null && clientId.equals(p.getClientId());
            if (p.isConnected() && !sameTab) {
                throw new GameActionException("Someone called " + name + " is already here. Pick another name.");
            }
            sessionToId.remove(p.getSession());
            p.setSession(session);
            p.setClientId(clientId);
            p.setDisconnectedAt(0);
            p.takeSeatBack();
            sessionToId.put(session, p.getId());
            return p;
        }

        if (gameStarted || isRoomFull()) {
            throw new GameActionException("The room is full. Try again when this game is over.");
        }

        Player player = Player.builder()
                .id(UUID.randomUUID())
                .name(name)
                .clientId(clientId)
                .session(session)
                .seat(freeSeat())
                .build();

        idToPlayer.put(player.getId(), player);
        sessionToId.put(session, player.getId());
        return player;
    }

    private Player playerAt(int seat) {
        return idToPlayer.values().stream().filter(p -> p.getSeat() == seat).findFirst().orElse(null);
    }

    private int freeSeat() {
        int seat = 0;
        while (playerAt(seat) != null) seat++;
        return seat;
    }

    // -------------------------------------------------------------------------
    // Bots
    // -------------------------------------------------------------------------

    private static final List<String> BOT_NAMES = List.of("Panda", "Tiger", "Crane", "Monkey", "Dragon", "Fox", "Rabbit");

    /** Before the game: fills an empty seat with a bot. Ignored if the seat was just taken. */
    public synchronized boolean addBot(int seat, BotLevel level) {
        if (gameStarted || seat < 0 || seat >= MAX_PLAYERS || playerAt(seat) != null) return false;

        Set<String> taken = new HashSet<>();
        idToPlayer.values().forEach(p -> taken.add(p.getName()));
        List<String> names = new ArrayList<>(BOT_NAMES);
        names.removeAll(taken);
        Collections.shuffle(names);

        Player bot = Player.builder().id(UUID.randomUUID()).name(names.get(0)).seat(seat).build();
        bot.letBotPlay(level, false);
        idToPlayer.put(bot.getId(), bot);
        return true;
    }

    public synchronized boolean removeBot(int seat) {
        Player p = playerAt(seat);
        if (gameStarted || p == null || !p.isRealBot()) return false;
        idToPlayer.remove(p.getId());
        return true;
    }

    public synchronized boolean hasHumans() {
        return idToPlayer.values().stream().anyMatch(p -> !p.isRealBot());
    }

    /** Nobody but bots has been here for at least this long. */
    public synchronized boolean abandonedFor(long ms) {
        long now = System.currentTimeMillis();
        return gameStarted && idToPlayer.values().stream().filter(p -> !p.isRealBot())
                .allMatch(p -> !p.isConnected() && p.getDisconnectedAt() > 0 && now - p.getDisconnectedAt() >= ms);
    }

    public synchronized Player getCurrentPlayer() {
        return currentPlayerId == null ? null : idToPlayer.get(currentPlayerId);
    }

    /** What the player in this seat may know: their own hand plus everything public. */
    public synchronized BotView viewFor(Player me) {
        int[] left = new int[MAX_PLAYERS];
        for (Player p : idToPlayer.values()) left[relative(p.getId(), me)] = p.getHandSize();
        return new BotView(
                Move.countRanks(me.getHand()), left, tableCombination,
                lastPlayedPlayerId == null ? -1 : relative(lastPlayedPlayerId, me),
                tablePoints, teamScores.get(me.getTeam()), teamScores.get(1 - me.getTeam()),
                firstEmptiedPlayerId == null ? -1 : relative(firstEmptiedPlayerId, me),
                history.stream().map(e -> new BotView.Event((e.seat() - me.getSeat() + MAX_PLAYERS) % MAX_PLAYERS,
                        e.play(), e.cards(), e.table(), e.points())).toList());
    }

    private int relative(UUID id, Player me) {
        return (idToPlayer.get(id).getSeat() - me.getSeat() + MAX_PLAYERS) % MAX_PLAYERS;
    }

    /** Keeps the public record of the game. Call before the action changes the table. play = null for a pass. */
    public synchronized void record(Player player, CardCombination play) {
        history.add(new BotView.Event(player.getSeat(), play, play == null ? null : Move.countRanks(play.getCards()),
                tableCombination, tablePoints));
    }

    public synchronized void removePlayer(WebSocketSession session) {
        UUID id = sessionToId.remove(session);
        if (id == null) return;

        if (gameStarted) {
            // The seat is held. Drop the session: it can still report "open" while closing.
            Player player = idToPlayer.get(id);
            player.setSession(null);
            player.setDisconnectedAt(System.currentTimeMillis());
        } else {
            idToPlayer.remove(id);
        }
    }

    /** Players who dropped out of a running game and have been gone for at least this long. */
    public synchronized List<Player> absentFor(long ms) {
        if (!gameStarted) return List.of();
        long now = System.currentTimeMillis();
        return idToPlayer.values().stream()
                .filter(p -> !p.isBot() && !p.isConnected() && p.getDisconnectedAt() > 0 && now - p.getDisconnectedAt() >= ms)
                .toList();
    }

    public synchronized Player getPlayer(WebSocketSession session) {
        UUID id = sessionToId.get(session);
        if (id == null) return null;
        return idToPlayer.get(id);
    }

    public synchronized Collection<Player> getPlayers() {
        return Collections.unmodifiableCollection(idToPlayer.values());
    }

    // -------------------------------------------------------------------------
    // Room / game state
    // -------------------------------------------------------------------------

    public synchronized boolean isRoomFull() {
        return idToPlayer.size() == MAX_PLAYERS;
    }

    public synchronized boolean hasStarted() {
        return gameStarted;
    }

    public synchronized void addToTable(CardCombination combo) {
        tableCombination = combo;
        tablePoints += combo.getPoints();
    }

    public synchronized List<Card> getTable() {
        return tableCombination == null ? List.of() : tableCombination.getCards();
    }

    /** Deals a new game to the four seated players. Used for the first game and for rematches. */
    public synchronized void startGame(long dealMsPerCard) {
        if (!isRoomFull()) return;

        // Seats are settled now: keep players in seat order from here on
        List<Player> seated = new ArrayList<>(idToPlayer.values());
        seated.sort(Comparator.comparingInt(Player::getSeat));
        idToPlayer.clear();
        seatOrder.clear();
        for (Player p : seated) {
            idToPlayer.put(p.getId(), p);
            seatOrder.add(p.getId());
            if (p.isBot()) p.letBotPlay(p.getBotLevel(), p.isStandIn()); // fresh memory each game
        }

        // Rematch: whoever went out first last time leads. Otherwise the first seat.
        UUID leader = firstEmptiedPlayerId != null ? firstEmptiedPlayerId : seatOrder.get(0);
        clearGameState();
        gameStarted = true;

        Deck deck = new Deck();
        deck.shuffle();

        teamScores.put(0, 0);
        teamScores.put(1, 0);

        for (int i = 0; i < seatOrder.size(); i++) {
            Player player = idToPlayer.get(seatOrder.get(i));
            player.setHand(deck.deal(CARDS_PER_PLAYER));
            player.setTeam(i % 2); // seats 0,2 -> team 0; seats 1,3 -> team 1
        }

        currentPlayerId = leader;
        this.dealMsPerCard = dealMsPerCard;
        dealEndsAt = System.currentTimeMillis() + dealMsPerCard * CARDS_PER_PLAYER * MAX_PLAYERS;
        log.info("Game started. Seat order: {}",
                seatOrder.stream()
                        .map(id -> idToPlayer.get(id).getName())
                        .toList());
    }

    public synchronized long getDealRemainingMs() {
        return Math.max(0, dealEndsAt - System.currentTimeMillis());
    }

    /** @return true once all four players have agreed to play again */
    public synchronized boolean voteRematch(UUID playerId) {
        rematchVotes.add(playerId);
        return getRematchVotes().size() == MAX_PLAYERS;
    }

    public synchronized Set<UUID> getRematchVotes() {
        Set<UUID> votes = new HashSet<>(rematchVotes);
        idToPlayer.values().stream().filter(Player::isBot).forEach(p -> votes.add(p.getId())); // bots always want more
        return votes;
    }

    public synchronized void advanceTurn() {
        int currentIndex = seatOrder.indexOf(currentPlayerId);
        int nextIndex = currentIndex;
        int attempts = 0;
        do {
            nextIndex = (nextIndex + 1) % seatOrder.size();
            attempts++;
        } while (idToPlayer.get(seatOrder.get(nextIndex)).getHand().isEmpty()
                && attempts <= seatOrder.size());
        currentPlayerId = seatOrder.get(nextIndex);
        log.info("Turn advanced to: {}", idToPlayer.get(currentPlayerId).getName());
    }

    public synchronized void registerPlay() {
        passCount = 0;
    }

    /** @return true if this pass ended the round */
    public synchronized boolean registerPass() {
        if (lastPlayedPlayerId == null) return false;
        passCount++;
        if (passCount < passesNeededToEndRound()) return false;

        roundWinnerId = lastPlayedPlayerId;

        int winnerTeam = idToPlayer.get(roundWinnerId).getTeam();
        addTeamScore(winnerTeam, tablePoints);
        checkScoreWinConditions(winnerTeam);

        // Explicitly decide who leads next round
        currentPlayerId = nextRoundLeader(roundWinnerId);

        tableCombination = null;
        tablePoints = 0;
        passCount = 0;
        lastPlayedPlayerId = null;
        log.info("Round complete. Winner: {}, next leader: {}",
                idToPlayer.get(roundWinnerId).getName(),
                idToPlayer.get(currentPlayerId).getName());
        return true;
    }

    /** Everyone still in the game must pass, except the last player if they're still in. */
    private int passesNeededToEndRound() {
        boolean lastPlayerStillIn = !emptiedPlayers.contains(lastPlayedPlayerId);
        return countActivePlayers() - (lastPlayerStillIn ? 1 : 0);
    }

    /** Winner leads; if the winner is out of cards, their teammate leads instead. */
    private UUID nextRoundLeader(UUID winnerId) {
        if (!emptiedPlayers.contains(winnerId)) return winnerId;

        int team = idToPlayer.get(winnerId).getTeam();
        for (UUID id : seatOrder) {
            if (!id.equals(winnerId) && idToPlayer.get(id).getTeam() == team) {
                return id; // teammate can't be out too, or DOUBLE_OUT would have ended the game
            }
        }
        return winnerId; // unreachable in a normal 2v2 game
    }

    public synchronized void addTeamScore(int team, int points) {
        teamScores.merge(team, points, Integer::sum);
    }

    public synchronized Map<Integer, Integer> getTeamScores() {
        return Collections.unmodifiableMap(teamScores);
    }

    public synchronized UUID consumeRoundWinnerId() {
        UUID winner = roundWinnerId;
        roundWinnerId = null;
        return winner;
    }

    public synchronized void registerHandEmptied(UUID playerId) {
        if (gameOver || emptiedPlayers.contains(playerId)) return;

        emptiedPlayers.add(playerId);
        int team = idToPlayer.get(playerId).getTeam();

        if (firstEmptiedPlayerId == null) {
            firstEmptiedPlayerId = playerId;
            firstEmptiedTeam = team;

            // Condition 1 can fire right here: this team may already have
            // banked >= 90 points from earlier rounds, in which case they
            // win the instant "first emptier" status is established --
            // no need to wait for this round to finish.
            if (teamScores.get(team) >= 90) {
                gameOver = true;
                winningTeam = team;
                winReason = WinReason.FIRST_EMPTIER_90;
                return;
            }
        }

        // Condition 3: both players on this team have emptied their hands
        long teamEmptiedCount = emptiedPlayers.stream()
                .map(idToPlayer::get)
                .filter(p -> p.getTeam() == team)
                .count();

        if (teamEmptiedCount >= 2) {
            gameOver = true;
            winningTeam = team;
            winReason = WinReason.DOUBLE_OUT;
        }
    }

    /** Call right after addTeamScore() awards a round's points to `scoringTeam`. */
    public synchronized void checkScoreWinConditions(int scoringTeam) {
        if (gameOver) return;

        if (teamScores.get(scoringTeam) >= 140) {
            gameOver = true;
            winningTeam = scoringTeam;
            winReason = WinReason.SCORE_140;
            return;
        }

        if (firstEmptiedTeam != null
                && scoringTeam == firstEmptiedTeam
                && teamScores.get(scoringTeam) >= 90) {
            gameOver = true;
            winningTeam = scoringTeam;
            winReason = WinReason.FIRST_EMPTIER_90;
        }
    }

    private int countActivePlayers() {
        return seatOrder.size() - emptiedPlayers.size();
    }

    /** Empties the room so a new group can join. */
    public synchronized void resetGame() {
        clearGameState();
        gameStarted = false;
        idToPlayer.clear();
        sessionToId.clear();
        seatOrder.clear();
    }

    /** Every per-game field must be cleared here, or it leaks into the next game. */
    private void clearGameState() {
        currentPlayerId = null;
        lastPlayedPlayerId = null;
        passCount = 0;
        roundWinnerId = null;
        emptiedPlayers.clear();
        firstEmptiedPlayerId = null;
        firstEmptiedTeam = null;
        gameOver = false;
        winningTeam = null;
        winReason = null;
        tableCombination = null;
        tablePoints = 0;
        teamScores.clear();
        rematchVotes.clear();
        history.clear();
        dealEndsAt = 0;
    }
}
