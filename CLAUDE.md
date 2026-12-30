# Paoyao backend
4-player card game server (Spring Boot, one in-memory room). Frontend: junanz225/Paoyao-Frontend.

- Run: `mvn spring-boot:run` (port 9090, `/ws/paoyao`). Timings are in `application.yaml` under `paoyao`.
- Play-test: use `playtest/` in the frontend repo. Play two games in a row; state leaking into the second game has been a real bug.
- Deploy: a push to `main` builds and restarts the `paoyao` systemd service on EC2. This wipes any running game. Logs: `sudo journalctl -u paoyao -f`.

Traps
- Every per-game field in `GameRoom` must be cleared in `clearGameState()`.
- Handle messages under `lock`, and use the wrapped session from `sessions`: raw sessions are not safe for concurrent sends.
- Message changes usually need a matching frontend change; push both.

Bots (`bot/`)
- `BotBrain` scores every legal play by weighing the strategies in the guide (`claude/paoyao-strategy.md` in the Claude project "Paoyao"; the numbers in comments refer to it). `HandPlanner` finds the best way to split a hand. Expert then plays its top choices out in imagined deals (`Lookahead`).
- Bots get a `BotView` only: never pass them other hands. Memory limits per level are deliberate, to keep them beatable.
- After changing them, run both tools in `src/test/.../bot` (compile with `mvn test-compile dependency:build-classpath -Dmdep.outputFile=/tmp/cp.txt`, then `java -cp target/classes:target/test-classes:$(cat /tmp/cp.txt) com.zhaojunan.paoyao_backend.bot.BotExamples`, or `BotArena 600`). BotExamples checks the guide's situations; BotArena plays the levels against each other (each should win at least 60% against the one below).
