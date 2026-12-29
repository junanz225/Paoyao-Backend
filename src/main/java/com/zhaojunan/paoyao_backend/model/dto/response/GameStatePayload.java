package com.zhaojunan.paoyao_backend.model.dto.response;

import lombok.Builder;
import lombok.Data;

import java.util.List;
import java.util.Map;

@Data
@Builder
public class GameStatePayload {

    private List<PlayerStateDTO> playerStates;
    private String currentTurnPlayerId;
    private TableStateDTO tableState;
    private int tablePoints;
    private Map<Integer, Integer> teamScores;
    private long dealMsPerCard;
    private long dealRemainingMs; // 0 once all cards are dealt

}
