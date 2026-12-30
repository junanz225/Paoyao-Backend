package com.zhaojunan.paoyao_backend.model.dto.response;

import com.zhaojunan.paoyao_backend.bot.BotLevel;
import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class PlayerStateDTO {

    private String playerId;
    private String playerName;
    private int cardCount;
    private int team;
    private boolean connected;
    private BotLevel botLevel; // null for a human
    private boolean standIn;   // the bot is holding this seat for a human who left

}
