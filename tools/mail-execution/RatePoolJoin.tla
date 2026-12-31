----------------------------- MODULE RatePoolJoin -----------------------------
EXTENDS Naturals
\* An invoice with two recipients shares its limit with two newsletters.
\* One connection, one extra borrower, one finite window before both recipients
\* fit. No new arrival or periodic polling wakes a stranded newsletter.
CONSTANT Fault
VARIABLES sender, holder, turn, peer, spare, connected, bumped, second, parked, fits
vars == <<sender, holder, turn, peer, spare, connected, bumped, second, parked, fits>>
Init == /\ sender = "try" /\ holder \in {"needs", "returning"}
        /\ turn = "sender" /\ peer = "waiting" /\ spare = "outside"
        /\ connected = FALSE /\ bumped = FALSE /\ second = "waiting"
        /\ parked = FALSE /\ fits = TRUE
Room == holder = "gone" /\ spare # "inside"
Yielded == sender \in {"register", "sleep", "awake"}
Priority == sender = "eligible" \/ (Yielded /\ Room)
Blocks == sender = "eligible" \/ (Yielded /\ Room /\ (Fault # "late" \/ sender # "awake"))
Miss ==
    /\ sender = "try" /\ ~Room /\ sender' = "miss"
    /\ UNCHANGED <<holder, turn, peer, spare, connected, bumped, second, parked, fits>>
Yield ==
    /\ sender = "miss" /\ Fault # "hold"
    /\ turn' = "free" /\ sender' = "register" /\ parked' = FALSE
    /\ UNCHANGED <<holder, peer, spare, connected, bumped, second, fits>>
\* A stolen opening must also wake followers when we return to sleep.
Register ==
    /\ sender = "register"
    /\ sender' = IF Room /\ Fault # "silent" THEN "awake" ELSE "sleep"
    /\ parked' = IF ~Room /\ Fault # "sleep" THEN FALSE ELSE parked
    /\ UNCHANGED <<holder, turn, peer, spare, connected, bumped, second, fits>>
ServeHolder ==
    /\ holder = "needs" /\ turn = "free" /\ Fault # "head"
    /\ holder' = "returning"
    /\ UNCHANGED <<sender, turn, peer, spare, connected, bumped, second, parked, fits>>
Return ==
    /\ holder = "returning" /\ holder' = "gone"
    /\ UNCHANGED <<sender, turn, peer, spare, connected, bumped, second, parked, fits>>
Wake ==
    /\ sender = "sleep" /\ Room /\ Fault # "silent" /\ sender' = "awake"
    /\ UNCHANGED <<holder, turn, peer, spare, connected, bumped, second, parked, fits>>
Reenter ==
    /\ sender = "awake"
    /\ sender' = IF Room THEN "eligible" ELSE "register"
    /\ UNCHANGED <<holder, turn, peer, spare, connected, bumped, second, parked, fits>>
StopWaiting ==
    /\ Yielded /\ sender' \in {"cancelled","expired","retired"}
    /\ parked' = FALSE /\ UNCHANGED <<holder, turn, peer, spare, connected, bumped, second, fits>>
BeginPeer ==
    /\ peer = "waiting" /\ turn = "free" /\ holder # "needs"
    /\ (~Priority \/ Fault = "requeue")
    /\ bumped' = Priority /\ turn' = "peer" /\ peer' = "preparing"
    /\ UNCHANGED <<sender, holder, spare, connected, second, parked, fits>>
EndPeer ==
    /\ peer = "preparing" /\ turn = "peer" /\ peer' = "done" /\ turn' = "free"
    /\ fits' = FALSE
    /\ UNCHANGED <<sender, holder, spare, connected, bumped, second, parked>>
Decide ==
    /\ Fault # "second"
    /\ peer = "done" /\ second = "waiting" /\ turn = "free" /\ ~parked
    /\ parked' = Blocks
    /\ second' = IF Blocks THEN second ELSE "done"
    /\ bumped' = (bumped \/ (Priority /\ ~Blocks))
    /\ UNCHANGED <<sender, holder, turn, peer, spare, connected, fits>>
Window ==
    /\ ~fits /\ fits' = TRUE
    /\ UNCHANGED <<sender, holder, turn, peer, spare, connected, bumped, second, parked>>
Resume ==
    /\ sender = "eligible" /\ (fits \/ Fault = "window") /\ (turn = "free" \/ Fault = "steal")
    /\ sender' = "try" /\ turn' = "sender"
    /\ UNCHANGED <<holder, peer, spare, connected, bumped, second, parked, fits>>
Compete ==
    /\ Room /\ spare = "outside" /\ ~connected /\ sender # "done"
    /\ spare' = "inside"
    /\ sender' = IF sender = "sleep" THEN "awake" ELSE sender
    /\ UNCHANGED <<holder, turn, peer, connected, bumped, second, parked, fits>>
GiveBack ==
    /\ spare = "inside" /\ spare' = "gone"
    /\ UNCHANGED <<sender, turn, holder, peer, connected, bumped, second, parked, fits>>
Borrow ==
    /\ Room /\ sender = "try" /\ turn = "sender"
    /\ connected' = TRUE /\ sender' = "preparing"
    /\ UNCHANGED <<holder, turn, peer, spare, bumped, second, parked, fits>>
Submit ==
    /\ sender = "preparing" /\ connected /\ turn = "sender"
    /\ sender' = "done" /\ turn' = "free" /\ connected' = FALSE /\ parked' = FALSE
    /\ UNCHANGED <<holder, peer, spare, bumped, second, fits>>
\* Parking must not depend on a competing borrower eventually returning.
NoStrandedPeer == ~(sender = "sleep" /\ ~Room /\ parked)
\* A stale notification can prompt inspection but cannot hand out a turn.
Stale ==
    /\ sender = "sleep" /\ ~Room /\ UNCHANGED vars
Work == Miss \/ Yield \/ Register \/ ServeHolder \/ Return \/ BeginPeer \/ EndPeer
        \/ Wake \/ Reenter \/ Decide \/ Window
        \/ Resume \/ GiveBack \/ Borrow \/ Submit
\* Stop is external. Fairness cannot force cancellation to rescue a stuck send.
Next == Work \/ StopWaiting \/ Compete \/ Stale
Run == Init /\ [][Next]_vars /\ WF_vars(Work)
TurnKept == ~bumped /\ (peer = "preparing" => turn = "peer")
Settled == sender \in {"done","cancelled","expired","retired"}
\* Room can reopen for the other callers after this waiter leaves.
StoppedStaysOut ==
    [][/\ (sender \in {"cancelled","expired","retired"} => sender' = sender)
       /\ (sender' \in {"cancelled","expired","retired"} => turn' # "sender" /\ ~connected')]_vars
BorrowersDone == holder = "gone" /\ spare # "inside"
PeersDone == peer = "done" /\ second = "done"
Drains == <>(Settled /\ BorrowersDone /\ PeersDone)
NoRepeatedMiss == ~(spare = "inside" /\ holder = "gone" /\ sender = "miss" /\ peer = "done")
NoDelayedTurn == ~(parked /\ sender = "awake" /\ ~fits)
\* The invoice needs both places in the current window. The first
\* newsletter consumes one. A retained holder still needs a free turn.
RateGrants == [][
    /\ (sender = "eligible" /\ sender' = "try" => fits /\ turn = "free")
    /\ (holder = "needs" /\ holder' = "returning" => turn = "free")
    /\ (peer = "preparing" /\ peer' = "done" => ~fits')
]_vars
=============================================================================
