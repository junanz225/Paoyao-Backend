# Paoyao backend
4-player card game server (Spring Boot, one in-memory room). Frontend: junanz225/Paoyao-Frontend.

- Run: `mvn spring-boot:run` (port 9090, `/ws/paoyao`). Timings are in `application.yaml` under `paoyao`.
- Play-test: use `playtest/` in the frontend repo. Play two games in a row; state leaking into the second game has been a real bug.
- Deploy: a push to `main` builds and restarts the `paoyao` systemd service on EC2. This wipes any running game. Logs: `sudo journalctl -u paoyao -f`.

Traps
- Every per-game field in `GameRoom` must be cleared in `clearGameState()`.
- Handle messages under `lock`, and use the wrapped session from `sessions`: raw sessions are not safe for concurrent sends.
- Message changes usually need a matching frontend change; push both.
