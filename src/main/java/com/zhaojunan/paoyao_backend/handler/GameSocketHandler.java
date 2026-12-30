package com.zhaojunan.paoyao_backend.handler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhaojunan.paoyao_backend.bot.BotLevel;
import com.zhaojunan.paoyao_backend.exception.GameActionException;
import com.zhaojunan.paoyao_backend.game.GameManager;
import com.zhaojunan.paoyao_backend.game.GameRoom;
import com.zhaojunan.paoyao_backend.mapper.PlayerMapper;
import com.zhaojunan.paoyao_backend.model.dto.request.JoinRequest;
import com.zhaojunan.paoyao_backend.model.dto.request.PlayCardRequest;
import com.zhaojunan.paoyao_backend.model.dto.response.GameEndPayload;
import com.zhaojunan.paoyao_backend.model.dto.response.PlayerHandPayload;
import com.zhaojunan.paoyao_backend.model.dto.response.GameStatePayload;
import com.zhaojunan.paoyao_backend.model.dto.response.PlayerDTO;
import com.zhaojunan.paoyao_backend.model.dto.response.PlayerStateDTO;
import com.zhaojunan.paoyao_backend.model.dto.WebSocketMessage;
import com.zhaojunan.paoyao_backend.model.dto.response.TableStateDTO;
import com.zhaojunan.paoyao_backend.model.entity.Player;
import com.zhaojunan.paoyao_backend.model.entity.Card;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.PingMessage;
import org.springframework.web.socket.PongMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Component
@Slf4j
public class GameSocketHandler extends TextWebSocketHandler {

    private static final int MAX_NAME_LENGTH = 12;
    private static final long FAST_DEAL_MS_PER_CARD = 10;
    /** Tells a tab that its seat was taken over by a newer connection. */
    private static final CloseStatus REPLACED = new CloseStatus(4000, "replaced");

    private final ObjectMapper mapper = new ObjectMapper();
    private final PlayerMapper playerMapper;
    private final GameManager gameManager;

    /** Thread-safe wrappers by session id; all sends and room lookups go through these. */
    private final Map<String, WebSocketSession> sessions = new ConcurrentHashMap<>();
    private final Map<String, Long> lastSeen = new ConcurrentHashMap<>();

    /** One room, one lock: keeps state changes and the messages about them in order. */
    private final Object lock = new Object();

    private boolean fastDeal = false;

    @Value("${paoyao.deal-ms-per-card}")
    private long dealMsPerCard;
    @Value("${paoyao.absent-timeout-ms}")
    private long absentTimeoutMs;
    @Value("${paoyao.absent-after-game-timeout-ms}")
    private long absentAfterGameTimeoutMs;
    @Value("${paoyao.all-absent-timeout-ms}")
    private long allAbsentTimeoutMs;

    @Value("${paoyao.bot-min-delay-ms}")
    private long botMinDelayMs;
    @Value("${paoyao.bot-extra-delay-ms}")
    private long botExtraDelayMs;
    private final Random random = new Random();

    public GameSocketHandler(GameManager gameManager, PlayerMapper playerMapper) {
        this.gameManager = gameManager;
        this.playerMapper = playerMapper;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        sessions.put(session.getId(), new ConcurrentWebSocketSessionDecorator(session, 5_000, 512 * 1024));
        lastSeen.put(session.getId(), System.currentTimeMillis());
        log.info("New connection: {}", session.getId());
    }

    @Override
    protected void handlePongMessage(WebSocketSession session, PongMessage message) {
        lastSeen.put(session.getId(), System.currentTimeMillis());
    }

    @Override
    protected void handleTextMessage(WebSocketSession rawSession, TextMessage message) {
        WebSocketSession session = sessions.get(rawSession.getId());
        if (session == null) return;
        lastSeen.put(session.getId(), System.currentTimeMillis());
        synchronized (lock) {
            handleMessage(session, message);
        }
    }

    private void handleMessage(WebSocketSession session, TextMessage message) {
        try {
            // Parse incoming JSON
            Map<String, Object> json = mapper.readValue(message.getPayload(), Map.class);
            String type = (String) json.get("type");
            if (type == null) {
                sendError(session, "Missing message type");
                return;
            }

            Object payloadObj = json.get("payload");
            Map<String, Object> payload =
                    payloadObj instanceof Map
                            ? (Map<String, Object>) payloadObj
                            : Map.of();

            switch (type) {
                case "join":
                    handleJoin(session, payload);
                    break;
                case "play_cards":
                    handlePlayCard(session, payload);
                    break;
                case "pass":
                    handlePass(session);
                    break;
                case "rematch":
                    handleRematch(session, Boolean.TRUE.equals(payload.get("accept")));
                    break;

                case "add_bot":
                    handleAddBot(session, payload);
                    break;
                case "remove_bot":
                    if (isSeated(session) && gameManager.getRoom().removeBot(seatIn(payload))) {
                        broadcast(playerListMessage());
                    }
                    break;
                case "bot_takeover":
                    if (isSeated(session)) letBotsStandIn(0);
                    break;

                default:
                    sendError(session, "Unknown message type: " + type);
            }

        } catch (Exception e) {
            log.error("Error handling message", e);
            sendError(session, "Invalid message format: " + e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // Incoming message handlers
    // -------------------------------------------------------------------------

    private void handleJoin(WebSocketSession session, Map<String, Object> json) {
        JoinRequest request = mapper.convertValue(json, JoinRequest.class);
        GameRoom room = gameManager.getRoom();

        String name = request.getName() == null ? "" : request.getName().trim();
        if (name.isEmpty() || name.length() > MAX_NAME_LENGTH) {
            send(session, message("join_rejected", "Please enter a name of up to " + MAX_NAME_LENGTH + " characters."));
            return;
        }

        // If the game already started, a successful join is a reconnect
        boolean isReconnect = room.hasStarted();
        WebSocketSession replaced = gameManager.getPlayers().stream()
                .filter(p -> p.getName().equals(name))
                .map(Player::getSession)
                .filter(Objects::nonNull)
                .findFirst().orElse(null);

        Player player;
        try {
            player = gameManager.join(session, name, request.getClientId());
        } catch (GameActionException e) {
            send(session, message("join_rejected", e.getMessage()));
            return;
        }
        if (replaced != null && replaced != session) {
            close(replaced, REPLACED);
        }

        safeSend(player, joinedMessage(player));

        if (isReconnect) {
            safeSend(player, gameStartMessage());
            broadcast(gameStateMessage()); // everyone sees them come back
            safeSend(player, handMessage("deal_cards", player));
            if (room.isGameOver()) {
                safeSend(player, gameEndMessage());
                safeSend(player, rematchStatusMessage());
            }
            return;
        }

        if (gameManager.getPlayers().stream().filter(p -> !p.isRealBot()).count() == 1) fastDeal = false;
        fastDeal |= request.isFast();
        broadcast(playerListMessage());

        if (room.isRoomFull()) {
            startGame();
        }
    }

    private boolean isSeated(WebSocketSession session) {
        return gameManager.getRoom().getPlayer(session) != null;
    }

    private int seatIn(Map<String, Object> payload) {
        return payload.get("seat") instanceof Number n ? n.intValue() : -1;
    }

    private void handleAddBot(WebSocketSession session, Map<String, Object> payload) {
        BotLevel level = BotLevel.valueOf(String.valueOf(payload.get("level")));
        GameRoom room = gameManager.getRoom();
        if (!isSeated(session) || !room.addBot(seatIn(payload), level)) return;

        broadcast(playerListMessage());
        if (room.isRoomFull()) {
            startGame();
        }
    }

    /** Bots take the seats of everyone who has been gone for at least this long. They get them back on return. */
    private void letBotsStandIn(long absentMs) {
        GameRoom room = gameManager.getRoom();
        if (room.isGameOver()) return;
        List<Player> absent = room.absentFor(absentMs);
        if (absent.isEmpty()) return;
        absent.forEach(p -> p.letBotPlay(BotLevel.REGULAR, true));
        broadcast(gameStateMessage());
    }

    private Player thinking;   // the bot about to move
    private long movesAt;

    /** Moves the bots along, one play at a time, at a human pace. */
    @Scheduled(fixedDelay = 100)
    public void moveBots() {
        synchronized (lock) {
            GameRoom room = gameManager.getRoom();
            Player player = room.getCurrentPlayer();
            if (player == null || !player.isBot() || room.isGameOver() || room.getDealRemainingMs() > 0) {
                thinking = null;
                return;
            }
            long now = System.currentTimeMillis();
            if (thinking != player) {
                thinking = player;
                movesAt = now + (fastDeal ? 100 : botMinDelayMs + random.nextLong(botExtraDelayMs));
            }
            if (now < movesAt) return;

            thinking = null; // the same bot may be up again right away, after winning a round
            try {
                gameManager.playBotTurn(player);
            } catch (RuntimeException e) {
                log.error("Bot '{}' failed to move, falling back", player.getName(), e);
                gameManager.playBotFallback(player);
            }
            afterMove();
        }
    }

    private void startGame() {
        gameManager.getRoom().startGame(fastDeal ? FAST_DEAL_MS_PER_CARD : dealMsPerCard);
        broadcast(gameStartMessage());
        broadcast(gameStateMessage());
        sendDealCards();
    }

    private void handleRematch(WebSocketSession session, boolean accept) {
        GameRoom room = gameManager.getRoom();
        Player player = room.getPlayer(session);
        if (player == null || !room.isGameOver()) return;

        if (!accept) {
            closeRoom(player.getName() + " left, so the table is closed.");
        } else if (room.voteRematch(player.getId())) {
            startGame();
        } else {
            broadcast(rematchStatusMessage());
        }
    }

    /** Sends everyone back to the join page and frees the room. */
    private void closeRoom(String reason) {
        log.info("Room closed: {}", reason);
        broadcast(message("room_closed", reason));
        gameManager.getRoom().resetGame();
    }

    /** Bots replace players who don't come back; the room is freed once no human is left. */
    @Scheduled(fixedDelay = 1_000)
    public void releaseAbandonedRoom() {
        synchronized (lock) {
            GameRoom room = gameManager.getRoom();
            if (!room.hasStarted()) return;

            if (room.abandonedFor(allAbsentTimeoutMs)) {
                closeRoom("Everyone left.");
            } else if (room.isGameOver()) {
                List<Player> absent = room.absentFor(absentAfterGameTimeoutMs);
                if (!absent.isEmpty()) {
                    closeRoom(absent.get(0).getName() + " didn't come back, so the table is closed.");
                }
            } else {
                letBotsStandIn(absentTimeoutMs);
            }
        }
    }

    /** Detects dead connections (e.g. a closed laptop) and keeps proxies from timing out. */
    @Scheduled(fixedDelay = 15_000)
    public void heartbeat() {
        String ping = toJson(message("ping", ""));
        long now = System.currentTimeMillis();
        for (WebSocketSession s : sessions.values()) {
            if (now - lastSeen.getOrDefault(s.getId(), now) > 50_000) {
                close(s, CloseStatus.SESSION_NOT_RELIABLE);
                continue;
            }
            try {
                s.sendMessage(new PingMessage());
                s.sendMessage(new TextMessage(ping)); // browsers can't see protocol pings
            } catch (Exception e) {
                log.debug("Ping failed: {}", e.getMessage());
            }
        }
    }

    private void handlePlayCard(WebSocketSession session, Map<String, Object> json) {
        PlayCardRequest request = mapper.convertValue(json, PlayCardRequest.class);

        List<Card> playedCards = request.getPlayedCards().stream().map(Card::fromString).toList();
        Player player = gameManager.playCards(session, playedCards);

        if (player == null) {
            return;
        }

        safeSend(player, handMessage("hand_update", player));
        afterMove();
    }

    private void handlePass(WebSocketSession session) {
        Player player = gameManager.pass(session);

        if (player == null) {
            return;
        }

        afterMove();
    }

    /** Tells everyone what a play or pass led to. */
    private void afterMove() {
        UUID roundWinnerId = gameManager.getRoom().consumeRoundWinnerId();
        if (roundWinnerId != null) {
            broadcast(roundEndMessage(roundWinnerId));
        }

        broadcast(gameStateMessage());
        broadcastGameEndIfOver();
    }

    // -------------------------------------------------------------------------
    // Message builders (no sending here)
    // -------------------------------------------------------------------------

    private <T> WebSocketMessage<T> message(String type, T payload) {
        return WebSocketMessage.<T>builder().type(type).payload(payload).build();
    }

    private WebSocketMessage<List<String>> rematchStatusMessage() {
        return message("rematch_status",
                gameManager.getRoom().getRematchVotes().stream().map(UUID::toString).toList());
    }

    private WebSocketMessage<PlayerDTO> joinedMessage(Player player) {
        return WebSocketMessage.<PlayerDTO>builder()
                .type("joined")
                .payload(playerMapper.toDTO(player))
                .build();
    }

    private WebSocketMessage<List<PlayerDTO>> playerListMessage() {
        List<PlayerDTO> playerDtos = gameManager.getPlayers().stream()
                .map(playerMapper::toDTO)
                .toList();

        return WebSocketMessage.<List<PlayerDTO>>builder()
                .type("player_list")
                .payload(playerDtos)
                .build();
    }

    private WebSocketMessage<List<PlayerDTO>> gameStartMessage() {
        List<PlayerDTO> playerDtos = gameManager.getPlayers().stream()
                .map(playerMapper::toDTO)
                .toList();

        return WebSocketMessage.<List<PlayerDTO>>builder()
                .type("game_start")
                .payload(playerDtos)
                .build();
    }

    private WebSocketMessage<GameStatePayload> gameStateMessage() {
        GameRoom room = gameManager.getRoom();

        List<PlayerStateDTO> playerStates = gameManager.getPlayers().stream()
                .map(player -> PlayerStateDTO.builder()
                        .playerId(player.getId().toString())
                        .playerName(player.getName())
                        .cardCount(player.getHandSize())
                        .team(player.getTeam())
                        .connected(player.isBot() || player.isConnected())
                        .botLevel(player.getBotLevel())
                        .standIn(player.isStandIn())
                        .build()
                )
                .toList();

        TableStateDTO tableState = TableStateDTO.builder()
                .lastPlayedPlayerId(Objects.toString(room.getLastPlayedPlayerId(), null))
                .cards(room.getTable().stream().map(Card::toString).toList())
                .bombTier(room.getTableCombination() != null && room.getTableCombination().isBomb()
                        ? room.getTableCombination().getBombTier() : 0)
                .build();

        GameStatePayload payload = GameStatePayload.builder()
                .playerStates(playerStates)
                .currentTurnPlayerId(Objects.toString(room.getCurrentPlayerId(), null))
                .tableState(tableState)
                .tablePoints(room.getTablePoints())
                .teamScores(room.getTeamScores())
                .dealMsPerCard(room.getDealMsPerCard())
                .dealRemainingMs(room.getDealRemainingMs())
                .build();

        return WebSocketMessage.<GameStatePayload>builder()
                .type("game_state")
                .payload(payload)
                .build();
    }

    private WebSocketMessage<PlayerHandPayload> handMessage(String type, Player player) {
        List<String> cardKeys = player.getHand().stream().map(Card::toString).toList();

        PlayerHandPayload payload = PlayerHandPayload.builder()
                .playerId(player.getId().toString())
                .cards(cardKeys)
                .build();

        return WebSocketMessage.<PlayerHandPayload>builder()
                .type(type)
                .payload(payload)
                .build();
    }

    private WebSocketMessage<GameEndPayload> gameEndMessage() {
        GameRoom room = gameManager.getRoom();

        GameEndPayload payload = GameEndPayload.builder()
                .winningTeam(room.getWinningTeam())
                .winReason(room.getWinReason())
                .teamScores(room.getTeamScores())
                .build();

        return WebSocketMessage.<GameEndPayload>builder()
                .type("game_end")
                .payload(payload)
                .build();
    }

    private WebSocketMessage<Map<String, Object>> roundEndMessage(UUID winnerId) {
        Player winner = gameManager.getPlayers().stream()
                .filter(p -> p.getId().equals(winnerId))
                .findFirst()
                .orElse(null);

        return WebSocketMessage.<Map<String, Object>>builder()
                .type("round_end")
                .payload(Map.of(
                        "winnerId", winnerId.toString(),
                        "winnerName", winner != null ? winner.getName() : "Unknown",
                        "teamScores", gameManager.getRoom().getTeamScores()
                ))
                .build();
    }

    // -------------------------------------------------------------------------
    // Sending helpers (all safe against closed sessions)
    // -------------------------------------------------------------------------

    private void broadcastGameEndIfOver() {
        if (!gameManager.getRoom().isGameOver()) return;
        broadcast(gameEndMessage());
        broadcast(rematchStatusMessage()); // bots have already agreed
    }

    /** Sends each player their own hand as a "deal_cards" message. */
    private void sendDealCards() {
        for (Player player : gameManager.getPlayers()) {
            safeSend(player, handMessage("deal_cards", player));
        }
    }

    /** Sends the message to every player whose session is still open. */
    private void broadcast(Object messageObj) {
        String json = toJson(messageObj);
        for (Player p : gameManager.getPlayers()) {
            sendRaw(p, json);
        }
    }

    /** Sends the message to one player; never throws. */
    private void safeSend(Player p, Object messageObj) {
        sendRaw(p, toJson(messageObj));
    }

    private void sendRaw(Player p, String json) {
        if (p.isConnected()) {
            sendRaw(p.getSession(), json);
        }
    }

    private void send(WebSocketSession s, Object messageObj) {
        sendRaw(s, toJson(messageObj));
    }

    private void sendRaw(WebSocketSession s, String json) {
        try {
            s.sendMessage(new TextMessage(json));
        } catch (Exception e) {
            log.warn("Send to session {} failed: {}", s.getId(), e.getMessage());
        }
    }

    private void close(WebSocketSession s, CloseStatus status) {
        try {
            s.close(status);
        } catch (Exception e) {
            log.debug("Close failed: {}", e.getMessage());
        }
    }

    private String toJson(Object obj) {
        try {
            return mapper.writeValueAsString(obj);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize message", e);
        }
    }

    private void sendError(WebSocketSession session, String msg) {
        send(session, message("error", msg));
    }

    @Override
    public void afterConnectionClosed(WebSocketSession rawSession, CloseStatus status) {
        log.info("Connection closed: {} status: {}", rawSession.getId(), status);
        lastSeen.remove(rawSession.getId());
        WebSocketSession session = sessions.remove(rawSession.getId());
        if (session == null) return;

        synchronized (lock) {
            gameManager.leave(session);
            if (!gameManager.getRoom().hasStarted() && !gameManager.getRoom().hasHumans()) {
                gameManager.getRoom().resetGame(); // don't leave bots waiting alone
            }
            // Before the game an empty seat is freed; during it, the others see who's missing
            broadcast(gameManager.getRoom().hasStarted() ? gameStateMessage() : playerListMessage());
        }
    }

}
