package forge.spike;

import forge.ai.LobbyPlayerAi;
import forge.game.Game;
import forge.game.player.Player;

/** LobbyPlayer whose in-game Player uses OUR controller, carrying seat + plan + models + arm. */
class LobbyPlayerLLM extends LobbyPlayerAi {
    private final String plan, smartModel, fastModel, mode;
    LobbyPlayerLLM(String name, String plan, String smartModel, String fastModel) {
        this(name, plan, smartModel, fastModel, "llm");
    }
    LobbyPlayerLLM(String name, String plan, String smartModel, String fastModel, String mode) {
        super(name, null); this.plan = plan; this.smartModel = smartModel; this.fastModel = fastModel; this.mode = mode;
    }
    /** The plan without its deck blocks and the seat's side, for a match's reframe (buildPlayers). */
    private String matchBase, side;
    void matchSeat(String base, String side) { this.matchBase = base; this.side = side; }
    /** The plan the seat's system prompt carries in {@code <your_deck>}. */
    String plan() { return plan; }
    @Override
    public Player createIngamePlayer(Game game, int id) {
        // A player of a preview COPY is the engine AI's, never the model's (PlayerLookahead.inPreview).
        if (PlayerLookahead.inPreview()) return super.createIngamePlayer(game, id);
        Player p = new Player(getName(), game, id);
        PlayerControllerLLM c = new PlayerControllerLLM(game, p, this, getName(), plan, smartModel, fastModel, mode);
        c.matchBase = matchBase;
        c.side = side;
        c.smartSpec = smartModel;
        c.fastSpec = fastModel;
        p.setFirstController(c);
        return p;
    }
}
