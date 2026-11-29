package com.zhaojunan.paoyao_backend.handler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Component
@Slf4j
public class GameSocketHandler extends TextWebSocketHandler {

    private final ObjectMapper mapper = new ObjectMapper();
    private final PlayerMapper playerMapper;
    private final GameManager gameManager;

    public GameSocketHandler(GameManager gameManager, PlayerMapper playerMapper) {
        this.gameManager = gameManager;
        this.playerMapper = playerMapper;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        log.info("New connection: {}", session.getId());
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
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

    private void handleJoin(WebSocketSession session, Map<String, Object> json) throws Exception {
        JoinRequest request = mapper.convertValue(json, JoinRequest.class);

        GameRoom room = gameManager.getRoom();
        // Captured BEFORE join(): if the game already started, a successful join is a reconnect
        boolean isReconnect = room.hasStarted();

        Player player = gameManager.join(session, request.getName());
        if (player == null) {
            sendError(session, "Room is full or game already started");
            return;
        }

        safeSend(player, joinedMessage(player));

        if (isReconnect) {
            // Resync only the returning player; don't touch or re-deal the others
            safeSend(player, gameStartMessage());
            safeSend(player, handMessage("deal_cards", player));
            safeSend(player, gameStateMessage());
            if (room.isGameOver()) {
                safeSend(player, gameEndMessage());
            }
            return;
        }

        broadcast(playerListMessage());

        if (room.isRoomFull()) {
            room.startGame();
            broadcast(gameStartMessage());
            sendDealCards();
            broadcast(gameStateMessage());
        }
    }

    private void handlePlayCard(WebSocketSession session, Map<String, Object> json) throws Exception {
        PlayCardRequest request = mapper.convertValue(json, PlayCardRequest.class);

        List<Card> playedCards = request.getPlayedCards().stream().map(Card::fromString).toList();
        Player player = gameManager.playCards(session, playedCards);

        if (player == null) {
            return;
        }

        safeSend(player, handMessage("hand_update", player));
        broadcast(gameStateMessage());
        broadcastGameEndIfOver();
    }

    private void handlePass(WebSocketSession session) {
        Player player = gameManager.pass(session);

        if (player == null) {
            return;
        }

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
                        .build()
                )
                .toList();

        TableStateDTO tableState = TableStateDTO.builder()
                .lastPlayedPlayerId(Objects.toString(room.getLastPlayedPlayerId(), null))
                .cards(room.getTable().stream().map(Card::toString).toList())
                .build();

        GameStatePayload payload = GameStatePayload.builder()
                .playerStates(playerStates)
                .currentTurnPlayerId(Objects.toString(room.getCurrentPlayerId(), null))
                .tableState(tableState)
                .tablePoints(room.getTablePoints())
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
        try {
            WebSocketSession s = p.getSession();
            if (s != null && s.isOpen()) {
                s.sendMessage(new TextMessage(json));
            }
        } catch (Exception e) {
            log.warn("Send to '{}' failed: {}", p.getName(), e.getMessage());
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
        try {
            WebSocketMessage<String> err = WebSocketMessage.<String>builder()
                    .type("error")
                    .payload(msg)
                    .build();
            session.sendMessage(new TextMessage(mapper.writeValueAsString(err)));
        } catch (Exception ignored) {}
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        log.info("Connection closed: {} status: {}", session.getId(), status);
        gameManager.leave(session);

        if (!gameManager.getRoom().hasOpenSession()) {
            gameManager.getRoom().resetGame();
        }

        try {
            broadcast(playerListMessage());
        } catch (Exception ignored) {
        }
    }

}