package com.zhaojunan.paoyao_backend.game;

import com.zhaojunan.paoyao_backend.exception.GameActionException;
import com.zhaojunan.paoyao_backend.model.entity.CardCombination;
import com.zhaojunan.paoyao_backend.model.entity.Player;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import com.zhaojunan.paoyao_backend.model.entity.Card;

import java.util.Collection;
import java.util.List;

@Component
@Slf4j
public class GameManager {

    @Getter
    private final GameRoom room = new GameRoom();

    public Player join(WebSocketSession session, String name, String clientId) {
        Player player = room.join(session, name, clientId);
        log.info("Player '{}' joined the room", name);
        return player;
    }

    public void leave(WebSocketSession session) {
        room.removePlayer(session);
    }

    public Player playCards(WebSocketSession session, List<Card> cards) {
        try {
            if (room.isGameOver()) {
                sendError(session, "Game has ended.");
                return null;
            }
            Player player = validateTurn(session);
            CardCombination play = CombinationClassifier.classify(cards);
            if (play == null) {
                throw new GameActionException("That's not a valid card combination");
            }
            if (!CombinationComparator.beats(room.getTableCombination(), play)) {
                throw new GameActionException("Your cards don't beat the cards on the table");
            }
            player.removeCards(cards);
            room.addToTable(play);
            room.setLastPlayedPlayerId(player.getId());
            room.registerPlay();
            if (player.getHand().isEmpty()) {
                room.registerHandEmptied(player.getId());
            }

            if (!room.isGameOver()) {
                room.advanceTurn(); // wherever this already happens
            }
            log.info("Player '{}' played: {}", player.getName(),
                    cards.stream().map(Card::toString).toList());
            return player;
        } catch (GameActionException e) {
            sendError(session, e.getMessage());
            return null;
        }
    }

    public Player pass(WebSocketSession session) {
        try {
            if (room.isGameOver()) {
                sendError(session, "Game has ended.");
                return null;
            }
            Player player = validateTurn(session);

            if (room.getLastPlayedPlayerId() == null) {
                throw new GameActionException("You must play — you're leading this round");
            }

            boolean roundEnded = room.registerPass();
            if (!room.isGameOver() && !roundEnded) {
                room.advanceTurn();
            }
            log.info("Player '{}' passed", player.getName());
            return player;
        } catch (GameActionException e) {
            sendError(session, e.getMessage());
            return null;
        }
    }

    public Collection<Player> getPlayers() {
        return room.getPlayers();
    }

    private Player validateTurn(WebSocketSession session) {
        Player player = room.getPlayer(session);
        if (player == null) {
            log.warn("Play/pass rejected: no player found for session {}", session.getId());
            throw new GameActionException("Player not found");
        }
        if (room.getDealRemainingMs() > 0) {
            throw new GameActionException("Cards are still being dealt");
        }
        if (!room.getCurrentPlayerId().equals(player.getId())) {
            log.warn("Player '{}' tried to act but it's not '{}''s turn",
                    player.getName(), player.getName());
            throw new GameActionException("Not your turn");
        }
        return player;
    }

    private void sendError(WebSocketSession session, String message) {
        try {
            session.sendMessage(
                    new TextMessage(errorJson(message))
            );
        } catch (Exception e) {
            log.error("Failed to send error message", e);
        }
    }

    private String errorJson(String message) {
        // Simple JSON for the frontend
        return String.format("{\"type\":\"error\",\"payload\":\"%s\"}", message);
    }

}
