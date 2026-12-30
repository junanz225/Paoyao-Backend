package com.zhaojunan.paoyao_backend.game;

import com.zhaojunan.paoyao_backend.bot.Move;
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
import java.util.function.Consumer;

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
        return act(session, player -> play(player, cards));
    }

    public Player pass(WebSocketSession session) {
        return act(session, this::pass);
    }

    /** Runs a human's action; a refused one is explained to them and returns null. */
    private Player act(WebSocketSession session, Consumer<Player> action) {
        try {
            Player player = room.getPlayer(session);
            if (player == null) throw new GameActionException("Player not found");
            action.accept(player);
            return player;
        } catch (GameActionException e) {
            log.warn("Action rejected: {}", e.getMessage());
            sendError(session, e.getMessage());
            return null;
        }
    }

    /** Lets the bot whose turn it is act, under exactly the same rules as a human. */
    public void playBotTurn(Player player) {
        Move move = player.getBot().choose(room.viewFor(player));
        if (move == null) pass(player);
        else play(player, move.toCards(player.getHand()));
    }

    /** Safety net if a bot ever breaks: pass, or lead the first card. Keeps the game going. */
    public void playBotFallback(Player player) {
        if (room.getLastPlayedPlayerId() != null) pass(player);
        else play(player, List.of(player.getHand().get(0)));
    }

    private void play(Player player, List<Card> cards) {
        validateTurn(player);
        CardCombination play = CombinationClassifier.classify(cards);
        if (play == null) {
            throw new GameActionException("That's not a valid card combination");
        }
        if (!CombinationComparator.beats(room.getTableCombination(), play)) {
            throw new GameActionException("Your cards don't beat the cards on the table");
        }
        player.removeCards(cards);
        room.record(player, play);
        room.addToTable(play);
        room.setLastPlayedPlayerId(player.getId());
        room.registerPlay();
        if (player.getHand().isEmpty()) {
            room.registerHandEmptied(player.getId());
        }
        if (!room.isGameOver()) {
            room.advanceTurn();
        }
        log.info("Player '{}' played: {}", player.getName(), cards);
    }

    private void pass(Player player) {
        validateTurn(player);
        if (room.getLastPlayedPlayerId() == null) {
            throw new GameActionException("You must play — you're leading this round");
        }
        room.record(player, null);
        boolean roundEnded = room.registerPass();
        if (!room.isGameOver() && !roundEnded) {
            room.advanceTurn();
        }
        log.info("Player '{}' passed", player.getName());
    }

    public Collection<Player> getPlayers() {
        return room.getPlayers();
    }

    private void validateTurn(Player player) {
        if (room.isGameOver()) {
            throw new GameActionException("Game has ended.");
        }
        if (room.getDealRemainingMs() > 0) {
            throw new GameActionException("Cards are still being dealt");
        }
        if (!player.getId().equals(room.getCurrentPlayerId())) {
            throw new GameActionException("Not your turn");
        }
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
