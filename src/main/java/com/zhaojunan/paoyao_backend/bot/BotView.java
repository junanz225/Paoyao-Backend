package com.zhaojunan.paoyao_backend.bot;

import com.zhaojunan.paoyao_backend.model.entity.CardCombination;

import java.util.List;

/**
 * Everything a bot may know: its own hand and what any player at the table can see.
 * Seats are relative: 0 = me, 1 = next (downstream), 2 = teammate, 3 = previous (upstream).
 */
public record BotView(
        int[] hand,
        int[] cardsLeft,
        CardCombination table,   // null = I lead
        int holder,              // who played what's on the table, -1 when leading
        int tablePoints,
        int ourScore,
        int theirScore,
        int firstOut,            // seat that went out first, -1 if nobody did
        List<Event> history      // this game's public actions, seats already relative
) {
    /** play == null means a pass on `table`. `points` = points on the table before the action. */
    public record Event(int seat, CardCombination play, int[] cards, CardCombination table, int points) {}
}
