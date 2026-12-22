VERDICT: MEDIUM
HEAD: 0e505ae0

Third pass on the branch. Nothing Java was run; Java findings are by reading the committed files and the pinned engine.
PCL = forge-overlay/forge-gui-desktop/src/main/java/forge/spike/PlayerControllerLLM.java.

Findings of 0caaf698: all four fixed. (1) Records in `unknown` are written as read, and the test has one with no stored
verification. (2) The count reaches the stack card before the payment. (3) The activation has a test on the menu's object and on
the stack's copy. (4) The ask scans to the first count the added cost cannot pay.

[MEDIUM] PCL:3754 (playStackWithCounts)  Forge's AI now picks the cards or creatures that pay the count the seat announced.
  scenario: an effect lets the seat cast March of Otherworldly Light. The seat announces two white cards to exile, and with
    the count now on the stack card its RaiseCost asks for two: AiCostDecision.visit(CostExile) takes them by
    ComputerUtil.chooseExileFrom (lowest power first), without asking the seat. Explosive Singularity's tapped
    creatures go the same way. Until this commit the count was lost on this path, so no such choice arose; the engine
    routine uses the same class, and controller-ownership.tsv records it for playSaFromPlayEffect ("AiCostDecision for
    non-mana costs"). The owner rule is that a choice the seat owns never goes to Forge's AI, and this copy is overlay
    code that can follow it.
  fix: `new LlmCostDecision(ai, sa, false)` here, as playNoStack (PCL:6725) does, without offerCancel; say so in the javadoc
    ("the same steps, the seat's cost decisions"), in ENGINE-PIN.md and in the ledger row. Test: March cast by an effect
    with three white cards in hand and count 2: the seat is asked which two and those two are exiled.
  confidence: CONFIRMED by reading (AiCostDecision.java:188-231, ComputerUtil.chooseExileFromList); not run

Asked:
- playStackWithCounts against ComputerUtil.playStack:221-253: the same steps in the same order with the same return
  values: canPayCost, the zone and position read before the move, moveToStack, addExtraKeywordCost, the CostPayment made
  before checkRestrictions, the rollback, the payment, Stack.add. The count loop is the only addition, and it runs before
  addExtraKeywordCost, so an ability copied there has the count too.
- forgetX(tgtSA) when not played is safe in all three cases. canPayCost refused: the card never moved, and the ability
  and card are cleared. Rolled back: rollbackAbility put the old card back as the ability's host, so that card is
  cleared. Payment failed: the engine leaves the card in the stack zone, there is nothing left to cast, and only a
  dead count is cleared. (If addExtraKeywordCost returned a copy, a rollback re-hosts the copy, and the old card may
  keep its count; no card that announces a count was found to take that path.)
- A failed payment leaves the card in the Stack zone, as the engine's routine does. Not new.

SIMPLIFY: none beyond the shared scan noted on 0caaf698.
STANDARDS: none found.
NOT CHECKED: any Java run, including the author's two "fails without the fix" claims and the acceptance run; the text of
  docs/STANDARDS.md.
