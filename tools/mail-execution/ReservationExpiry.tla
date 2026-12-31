---------------------- MODULE ReservationExpiry ----------------------
EXTENDS Admission
\* The scheduler can return after another caller has reclaimed the place.
\* The probe uses the other reservation identity at the same one-place gate.
CONSTANT Callback
ASSUME Places = 1 /\ Callback \in BOOLEAN
Owner == IF Callback THEN "listener" ELSE "direct"
Other == IF Callback THEN "direct" ELSE "listener"

VARIABLES timer, elapsed, delivered, transfer, entered, successor, revoked
expiryVars == <<vars, timer, elapsed, delivered, transfer, entered, successor, revoked>>
ExpiryInit ==
    /\ Init /\ timer = "idle" /\ elapsed = FALSE /\ delivered = FALSE
    /\ transfer = "pending" /\ entered = "waiting" /\ successor = FALSE /\ revoked = FALSE

RequestTimed ==
    /\ Join(Owner) /\ UNCHANGED <<timer, elapsed, delivered, transfer, entered, successor, revoked>>
HoldTimed ==
    /\ Allocate(Owner) /\ timer' = "installing"
    /\ UNCHANGED <<elapsed, delivered, transfer, entered, successor, revoked>>
Install ==
    /\ timer = "installing" /\ timer' = "installed"
    /\ UNCHANGED <<vars, elapsed, delivered, transfer, entered, successor, revoked>>

\* Passing the deadline alone neither delivers the alarm nor updates the gate.
Elapse ==
    /\ timer # "idle" /\ ~elapsed /\ elapsed' = TRUE
    /\ UNCHANGED <<vars, timer, delivered, transfer, entered, successor, revoked>>

DeliverAlarm ==
    /\ elapsed /\ ~delivered /\ delivered' = TRUE
    /\ IF Owner \in held THEN ReturnUnused(Owner)
       ELSE IF successor /\ Variant = "stale" THEN ReturnUnused(Other)
       ELSE UNCHANGED vars
    /\ UNCHANGED <<timer, elapsed, transfer, entered, successor, revoked>>

\* Admission checks the deadline before assigning another place, even
\* while the scheduler has yet to reply. No waiter can intervene here.
ClaimSuccessor ==
    /\ timer # "idle" /\ ~draining /\ Other \notin requested
    /\ Free > 0 \/ (Owner \in held /\ elapsed)
    /\ held' = {Other} /\ requested' = requested \cup {Other}
    /\ successor' = TRUE
    /\ UNCHANGED <<queue, admitted, reporting, registration, callback, draining, spent, jumped,
                   timer, elapsed, delivered, transfer, entered, revoked>>

ReturnSuccessor ==
    /\ successor /\ ReturnUnused(Other) /\ successor' = FALSE
    /\ UNCHANGED <<timer, elapsed, delivered, transfer, entered, revoked>>

BeginCallback ==
    /\ Callback /\ timer = "installed" /\ entered = "waiting"
    /\ IF Owner \in held /\ ~elapsed
       THEN Enter /\ entered' = "entered"
       ELSE /\ IF Owner \in held THEN ReturnUnused(Owner) ELSE UNCHANGED vars
            /\ entered' = IF Variant = "detached" /\ registration = "closing" THEN "entered" ELSE "skipped"
    /\ UNCHANGED <<timer, elapsed, delivered, transfer, successor, revoked>>

RetireListener ==
    /\ Callback /\ timer # "idle" /\ Close
    /\ UNCHANGED <<timer, elapsed, delivered, transfer, entered, successor, revoked>>

EndCallback ==
    /\ Callback /\ Exit
    /\ UNCHANGED <<timer, elapsed, delivered, transfer, entered, successor, revoked>>

ReturnGrant ==
    /\ ~Callback /\ timer = "installed" /\ transfer = "pending"
    /\ IF Owner \in held THEN ReturnUnused(Owner) ELSE UNCHANGED vars
    /\ transfer' = "returned"
    /\ UNCHANGED <<timer, elapsed, delivered, entered, successor, revoked>>

\* This projection starts inside the Mailer. Shutdown revokes only a
\* place still held at that instant. An earlier expiry keeps its reason.
CloseGate ==
    /\ revoked' = (Owner \in held)
    /\ timer # "idle" /\ Shutdown /\ successor' = FALSE
    /\ UNCHANGED <<timer, elapsed, delivered, transfer, entered>>

TryConsume ==
    /\ timer = "installed" /\ transfer = "pending"
    /\ ~Callback \/ callback = "inside"
    /\ IF revoked \/ (draining /\ Variant = "erase")
       THEN UNCHANGED vars /\ transfer' = "EXECUTOR_SHUT_DOWN"
       ELSE IF elapsed /\ Variant # "elapsed"
            THEN /\ IF Owner \in held THEN ReturnUnused(Owner) ELSE UNCHANGED vars
                 /\ transfer' = "RESERVATION_EXPIRED"
            ELSE Consume(Owner) /\ transfer' = "sent"
    /\ UNCHANGED <<timer, elapsed, delivered, entered, successor, revoked>>

FinishSend ==
    /\ Finish(Owner)
    /\ UNCHANGED <<timer, elapsed, delivered, transfer, entered, successor, revoked>>

ExpiryNext ==
    \/ RequestTimed \/ HoldTimed \/ Install \/ BeginCallback \/ EndCallback
    \/ Elapse \/ DeliverAlarm \/ ClaimSuccessor \/ ReturnSuccessor
    \/ ReturnGrant \/ RetireListener \/ TryConsume \/ FinishSend \/ CloseGate
    \/ UNCHANGED expiryVars
Expiry == ExpiryInit /\ [][ExpiryNext]_expiryVars

\* Isolate the pre-entry listener retirement while schedule() is on hold.
Detached == ExpiryInit /\ [][RequestTimed \/ HoldTimed \/ RetireListener \/ Install \/ BeginCallback
                            \/ UNCHANGED expiryVars]_expiryVars
CloseFirst == timer # "installed" \/ registration = "closing"
TimeLimitsEntry == [][(elapsed /\ BeginCallback) => entered' # "entered"]_expiryVars
TimeLimitsConsumption == [][(elapsed /\ TryConsume) => transfer' # "sent"]_expiryVars
ExpiryWins == [][(~revoked /\ elapsed /\ TryConsume) => transfer' = "RESERVATION_EXPIRED"]_expiryVars
SuccessorOwnsPlace == successor => Other \in held
NoLateEntry == [][(registration # "open" /\ BeginCallback) => entered' # "entered"]_expiryVars

\* Refusing every request would also prevent late entry and spending.
\* The old alarm must release its own unused grant, even without a poll.
LiveGrantUsable ==
    timer = "installed" /\ Owner \in held /\ ~elapsed /\ (~Callback \/ callback = "inside")
    => ENABLED (ExpiryNext /\ TryConsume /\ transfer' = "sent")
ReservationDecision == [][
    /\ (DeliverAlarm => Owner \notin held')
    /\ (TryConsume /\ revoked => transfer' = "EXECUTOR_SHUT_DOWN")
    /\ (~elapsed /\ Owner \in held =>
        /\ (BeginCallback => entered' = "entered")
        /\ (TryConsume => transfer' = "sent" /\ Owner \in admitted'))
]_expiryVars

Room == IF draining THEN "EXECUTOR_SHUT_DOWN" ELSE IF Free = 0 THEN "busy" ELSE "free"
Installation == IF Callback THEN entered ELSE "returned"
Retirement == IF callback = "inside" THEN "closing" ELSE "closed"
=======================================================================
