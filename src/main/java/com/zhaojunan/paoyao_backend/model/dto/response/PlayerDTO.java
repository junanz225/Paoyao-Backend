package com.zhaojunan.paoyao_backend.model.dto.response;

import com.zhaojunan.paoyao_backend.bot.BotLevel;
import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class PlayerDTO {

    private String playerId;
    private String playerName;
    private int seat;
    private BotLevel botLevel; // null for a human

}
