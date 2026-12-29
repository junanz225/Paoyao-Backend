package com.zhaojunan.paoyao_backend.model.dto.request;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request sent by the frontend when a player wants to join the game room.
 * Example JSON:
 * {
 *   "type": "join",
 *   "name": "Alice"
 * }
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class JoinRequest {

    private String name; // player display name
    private String clientId; // random per-tab id, lets a refreshed/reconnected tab reclaim its seat
    private boolean fast; // deal quickly (testing)

}
