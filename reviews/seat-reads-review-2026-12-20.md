# Review of fix/seat-reads at 6ed360fb (read-only, 2026-12-20)

Verdict BLOCKER. A worker is on every item (started 09:37 UTC).

- BLOCKER (hidden information): a token copy of a face-down permanent reads "[token copy of <hidden name>]"
  (Cackling Counterpart on a face-down Exalted Angel: the token is built from the original's paper card).
- HIGH: an opponent's normal draw is reported as an unrevealed tutor when the seat renders nothing until its next
  turn (drawnThisTurn is cleared at cleanup; the line is decided at settle time, not at the event).
- MEDIUM: a revealed tutor reads "reveals Forest" and "(not revealed)"; the line names the zone's owner as the
  actor (the seat's own Praetor's Grasp reads as the rival's move); a copy of a kicked spell shows only "[copy]";
  `cardText` now feeds the legacy profiles' deck text (frozen profiles change); "drew 1 this turn" on nearly every
  ask; the test's zero-suppression assertion checks a string the code never prints; waterbend not excluded from
  the adjusted menu cost.
- LOW: "other face" repeats the name on the seat's own face-down card; the TOKENS header says cards.
- Checked clean: `otherFace` is inside the identity gate; the history line has no names or ids; castMarks reads the
  stack instance, skips abilities, makes no exile claim for escape or retrace; adjustedMana leaves no marks and
  returns null on an unchanged cost (byte-identical label); the TOKENS block is one entry per token name.
