-------------------------- MODULE AdmissionHandoff --------------------------
EXTENDS Admission
\* Billing's first task was offered before the incumbent(s) filled the gate.
\* The Java driver occupies each place with an untimed SendReservation.
\* Use Admission's "send" and "retry" slots to represent that occupancy.
\* Only their admission lifetime matters. Neither submits a message.
\* With one place "direct" is another waiter and "retry" represents Orders'
\* first claim. With two places "direct" is Billing's sibling.
ASSUME Places \in {1, 2}
VARIABLES phase, immediate, announced, offers
handoffVars == <<vars, phase, immediate, announced, offers>>
HandoffInit ==
    /\ Init /\ phase = "occupying" /\ immediate = "pending"
    /\ announced = FALSE /\ offers = IF Places = 1 THEN 1 ELSE 0

\* Reuse the gate's FIFO and ownership decisions. Additional state records
\* observation points and what was visible before another caller resumed.
At(before, after) == phase = before /\ phase' = after
Stable == UNCHANGED <<immediate, announced, offers>>
Occupy == At("occupying", "incumbent") /\ Join("send") /\ Stable
HoldFirst ==
    /\ At("incumbent", IF Places = 1 THEN "full" ELSE "initial")
    /\ Allocate("send") /\ Stable

\* Outstanding offers count against this source only until they hold a grant.
\* The initial inspection and the inspection after a wake must both stop
\* offering when the remaining free places are covered.
Inspect ==
    /\ phase \in {"initial", "refresh"}
    /\ phase' = IF phase = "initial" THEN "offered" ELSE "another"
    /\ LET occupied == IF Variant = "double" THEN Cardinality(held) ELSE 0
           room == IF phase = "initial" \/ announced THEN Free - occupied ELSE 0
       IN offers' = IF room > offers THEN room ELSE offers
    /\ UNCHANGED <<vars, immediate, announced>>

CoverSpare == At("offered", "taking") /\ Join("retry") /\ Stable
HoldSecond == At("taking", "full") /\ Allocate("retry") /\ Stable
WaitBilling == At("full", "waiting") /\ Join("listener") /\ Stable
WaitDirect ==
    /\ Places = 1 /\ phase = "waiting" /\ registration = "open" /\ "direct" \notin requested
    /\ Join("direct") /\ UNCHANGED phase /\ Stable
CloseBilling ==
    /\ Places = 1 /\ phase = "waiting" /\ Close /\ UNCHANGED phase
    /\ offers' = 0 /\ UNCHANGED <<immediate, announced>>

\* No waiter runs between these returns and the immediate request. If
\* Billing closes, a still-sleeping callback cannot block the next caller.
ReturnWorker ==
    /\ At("waiting", IF Places = 1 THEN "probe" ELSE "returning")
    /\ Finish("send") /\ Stable
TryNow ==
    /\ At("probe", IF queue = <<>> THEN "orders" ELSE "claim")
    /\ LET stale == Variant = "stale" /\ registration = "closing"
           allowed == (queue = <<>> /\ ~stale) \/ Variant = "jump"
       IN immediate' = IF allowed /\ Free > 0 THEN "granted" ELSE "blocked"
    /\ UNCHANGED <<vars, announced, offers>>

\* The two-place run still has a live waiter when both places return.
ReturnSecond ==
    /\ At("returning", "claim") /\ Finish("retry")
    /\ announced' = (queue = <<>>)
    /\ UNCHANGED <<immediate, offers>>
GrantNext ==
    /\ At("claim", "granted")
    /\ \E c \in {"listener","direct"} : Allocate(c)
    /\ announced' = (Variant # "silent" /\ queue' = <<>> /\ Free' > 0)
    /\ offers' = IF callback' = "checking" THEN offers - 1 ELSE offers
    /\ UNCHANGED immediate
ClaimWinner ==
    /\ At("granted", IF Places = 1 THEN "holding" ELSE "refresh")
    /\ IF "listener" \in held THEN Enter ELSE UNCHANGED vars
    /\ Stable
ReturnNext ==
    /\ At("holding", IF queue = <<>> THEN "orders" ELSE "claim")
    /\ IF "listener" \in held THEN Exit ELSE ReturnUnused("direct")
    /\ Stable

\* Java returns the winning reservation before letting Orders run. Probe
\* grants are held until this point and their return is folded into this step.
RegisterOrders == At("orders", "successor") /\ Join("retry") /\ Stable
EnterOrders == At("successor", "done") /\ Allocate("retry") /\ Stable

\* A second task can take the spare place while the first callback is held.
JoinSibling == At("another", "sibling") /\ offers > 0 /\ Join("direct") /\ Stable
ClaimSibling ==
    /\ At("sibling", "both") /\ Allocate("direct")
    /\ offers' = offers - 1 /\ UNCHANGED <<immediate, announced>>
ReturnBilling == At("both", "last") /\ Exit /\ Stable
CloseOffers == At("last", "done") /\ ReturnUnused("direct") /\ Stable

HandoffNext ==
    \/ Occupy \/ HoldFirst \/ Inspect \/ CoverSpare \/ HoldSecond
    \/ WaitBilling \/ WaitDirect \/ CloseBilling \/ ReturnWorker \/ TryNow
    \/ ReturnSecond \/ GrantNext \/ ClaimWinner \/ ReturnNext
    \/ RegisterOrders \/ EnterOrders \/ JoinSibling \/ ClaimSibling
    \/ ReturnBilling \/ CloseOffers
    \/ (phase = "done" /\ UNCHANGED handoffVars)
Handoff == HandoffInit /\ [][HandoffNext]_handoffVars

NoHiddenOpening == (phase = "orders" /\ registration = "closing" /\ "direct" \notin requested)
                      => immediate = "granted"
RespectWaiters == phase = "claim" /\ Places = 1 => immediate = "blocked"
SparePublished == Places = 2 =>
    /\ (phase = "claim" => ~announced)
    /\ (phase = "granted" => announced)
OneOfferPerPlace == phase \in {"offered", "another"} => offers = Free
LeaveIfHeld == IF phase = "holding" THEN ReturnNext ELSE UNCHANGED handoffVars
Winner == IF "listener" \in held THEN "billing" ELSE IF "direct" \in held THEN "direct" ELSE "none"
Successor == IF "retry" \in admitted THEN "orders" ELSE "none"
OfferCount == IF offers = 1 THEN "one" ELSE "other"
TwoHeld == IF Cardinality(held) = 2 THEN "two" ELSE "missing"
TwoFree == IF Free = 2 THEN "two" ELSE "missing"
BeforeClaim == IF announced THEN "early" ELSE "quiet"
Publication == IF announced THEN "announced" ELSE "missing"
=============================================================================
