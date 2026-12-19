package forge.spike;

import forge.ai.LobbyPlayerAi;
import forge.game.Game;
import forge.game.player.Player;

/** LobbyPlayer whose in-game Player uses the AI-logging controller (CONTROLLER_A/B = "ai-log"). */
class LobbyPlayerAiLogging extends LobbyPlayerAi {
    LobbyPlayerAiLogging(String name) { super(name, null); }
    @Override
    public Player createIngamePlayer(Game game, int id) {
        Player p = new Player(getName(), game, id);
        p.setFirstController(new PlayerControllerAiLogging(game, p, this, getName()));
        return p;
    }
}
