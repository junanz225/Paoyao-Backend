package com.zhaojunan.paoyao_backend.model.entity;

import com.zhaojunan.paoyao_backend.bot.BotBrain;
import com.zhaojunan.paoyao_backend.bot.BotLevel;
import com.zhaojunan.paoyao_backend.exception.GameActionException;
import lombok.Builder;
import lombok.Data;
import lombok.AllArgsConstructor;
import lombok.NoArgsConstructor;
import org.springframework.web.socket.WebSocketSession;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

/**
 * Represents a player in the single Paoyao room.
 * - playerId: stable UUID used to identify the player (useful for logs/reconnect later)
 * - name: display name provided by the frontend
 * - session: the active WebSocketSession (may be null if not connected)
 */
@Builder
@Data
@AllArgsConstructor
@NoArgsConstructor
public class Player {

    private UUID id;
    private String name;
    private WebSocketSession session;
    private String clientId;
    private long disconnectedAt; // epoch ms, only meaningful while !isConnected()
    private List<Card> hand = new ArrayList<>();
    private int team; // 0 or 1
    private int seat; // 0..3, partners sit at 0/2 and 1/3
    private BotBrain bot; // plays for this seat; null for a human
    private BotLevel botLevel;
    private boolean standIn; // the bot is holding the seat for a human who left

    public void removeCards(List<Card> cards) {
        List<Card> mutableHand = new ArrayList<>(hand);

        for (Card card : cards) {
            if (!mutableHand.remove(card)) {
                throw new GameActionException("You don't have that card: " + card);
            }
        }

        hand = mutableHand;
    }

    public void letBotPlay(BotLevel level, boolean standIn) {
        this.botLevel = level;
        this.bot = new BotBrain(level, new Random());
        this.standIn = standIn;
    }

    public void takeSeatBack() {
        bot = null;
        botLevel = null;
        standIn = false;
    }

    public boolean isBot() {
        return bot != null;
    }

    /** A bot of its own, not one standing in for a human. */
    public boolean isRealBot() {
        return bot != null && !standIn;
    }

    public boolean isConnected() {
        return session != null && session.isOpen();
    }

    public int getHandSize() {
        return hand.size();
    }

}
