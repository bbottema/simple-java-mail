----------------------- MODULE SelectorRecoveryJoin -----------------------
\* One of two pool members is leased throughout. The other is cooling down.
\* A listener and the blocked selector each subscribe to that same recovery.
EXTENDS Naturals, Sequences
CONSTANT Fault
ASSUME Fault \in {"none", "shared", "silent"}
VARIABLES watch, selector, relay, pool, route, wake, second, lost
Listener == INSTANCE WatchLifetime WITH Variant <- "correct"
Waiting == INSTANCE WatchLifetime WITH Variant <- "correct", watch <- selector
Health == INSTANCE Recovery WITH Variant <- "correct"
Group == INSTANCE Routing WITH StaleOrder <- FALSE, ForgetExclusion <- FALSE,
                               BRegisteredFirst <- FALSE, WaitBudget <- 1
allVars == <<watch, selector, relay, pool, route, wake, second, lost>>
Begin ==
    /\ Listener!Init /\ Waiting!Init /\ Health!Init /\ Group!Init
    /\ pool.members = {"A", "B"} /\ ~pool.cached
    /\ wake = "none" /\ second = "idle" /\ lost = FALSE

Lease ==
    /\ ~relay.started /\ "B" \in pool.free /\ Group!ChangeRoom("B")
    /\ UNCHANGED <<watch, selector, relay, wake, second, lost>>
Outage ==
    /\ "B" \notin pool.free /\ Health!Outage
    /\ UNCHANGED <<watch, selector, pool, route, wake, second, lost>>
Listen ==
    /\ relay.status = "cooling" /\ Listener!Begin
    /\ UNCHANGED <<selector, relay, pool, route, wake, second, lost>>
Wait ==
    /\ watch.phase = "reading" /\ Waiting!Begin
    /\ UNCHANGED <<watch, relay, pool, route, wake, second, lost>>
Retire ==
    /\ selector.phase = "reading" /\ Listener!Retire
    /\ lost' = (Fault = "shared" /\ relay.status = "cooling")
    /\ UNCHANGED <<selector, relay, pool, route, wake, second>>
Due ==
    /\ selector.phase = "reading" /\ Health!Due
    /\ UNCHANGED <<watch, selector, pool, route, wake, second, lost>>

\* An independent alarm can mask an accidentally removed subscription. Check
\* each path separately before allowing the strategy to bind its candidate.
Deliver(kind) ==
    /\ relay.status = "due" /\ wake = "none" /\ watch.retired
    /\ wake' = IF lost /\ kind = "signal" THEN "missed" ELSE kind
    /\ UNCHANGED <<watch, selector, relay, pool, route, second, lost>>
Signal == wake = "none" /\ Deliver("signal")
Alarm == wake = "none" /\ Deliver("alarm")
Inspect ==
    /\ wake \in {"alarm", "signal"} /\ Group!InspectEligibility
    /\ UNCHANGED <<watch, selector, relay, wake, second, lost>>
Select ==
    /\ Group!SelectMember
    /\ UNCHANGED <<watch, selector, relay, wake, second, lost>>
Bind ==
    /\ Group!BindMember /\ Waiting!Retire
    /\ UNCHANGED <<watch, relay, wake, second, lost>>

\* Selecting a registration leaves the right to try it unclaimed. Only an
\* admitted visit can move it to checking. If it leaves before answering,
\* the second selector must wake without help from the occupied member.
Claim ==
    /\ route.phase = "Chosen" /\ Health!ClaimA
    /\ UNCHANGED <<watch, selector, pool, route, wake, second, lost>>
Compete ==
    /\ relay.a = "claimed" /\ second = "idle" /\ Health!ClaimB
    /\ second' = "checked" /\ UNCHANGED <<watch, selector, pool, route, wake, lost>>
WaitAgain ==
    /\ relay.a = "claimed" /\ relay.b = "skipped" /\ second = "checked"
    \* A fresh visit after losing the first claim. The previous visit never owned a recheck.
    /\ relay' = [relay EXCEPT !.b = "idle"] /\ second' = "waiting"
    /\ UNCHANGED <<watch, selector, pool, route, wake, lost>>
Abandon ==
    /\ second = "waiting" /\ Health!CancelA
    /\ second' = IF Fault = "silent" THEN "missed" ELSE "woken"
    /\ UNCHANGED <<watch, selector, pool, route, wake, lost>>
TakeOver ==
    /\ second = "woken" /\ Health!ClaimB /\ second' = "claimed"
    /\ UNCHANGED <<watch, selector, pool, route, wake, lost>>
Connect ==
    /\ second \in {"checked", "claimed"} /\ Health!ConnectedA
    /\ UNCHANGED <<watch, selector, pool, route, wake, second, lost>>
Restore ==
    /\ relay.a = "finished" /\ Health!ConnectedB
    /\ UNCHANGED <<watch, selector, pool, route, wake, second, lost>>
Late ==
    /\ relay.status = "ready" /\ Health!BackgroundFailed
    /\ UNCHANGED <<watch, selector, pool, route, wake, second, lost>>

Done == relay.background = "finished" /\ relay.status = "ready"
Advance ==
    \/ Lease \/ Outage \/ Listen \/ Wait \/ Retire \/ Due \/ Signal \/ Alarm
    \/ Inspect \/ Select \/ Bind \/ Claim \/ Compete \/ WaitAgain \/ Abandon \/ TakeOver
    \/ Connect \/ Restore \/ Late
    \/ Done /\ UNCHANGED allVars
Run == Begin /\ [][Advance]_allVars /\ WF_allVars(Advance)
RestoresRoom == <>Done
WakeSurvives == wake # "missed"
WithdrawalWakes == second # "missed"
Resumed == IF second = "woken" THEN "woken" ELSE "missed"
Safe ==
    /\ Listener!SubscriptionsLive /\ Waiting!SubscriptionsLive /\ Health!ExclusiveRecheck
    /\ (route.chosen # "None" => route.chosen = "A" /\ "B" \notin pool.free)
    /\ (relay.status = "checking" => route.phase = "Chosen")
    /\ (second = "claimed" /\ relay.b = "claimed" => relay.status = "checking")
    /\ route.submissions = 0

WaitingRoom == IF relay.status = "cooling" /\ "B" \notin pool.free THEN "busy" ELSE "ready"
Detached == IF watch.retired /\ ~selector.retired THEN "one" ELSE "wrong"
Awake == IF wake \in {"signal", "alarm"} THEN "woken" ELSE "missed"
Chosen == IF route.chosen = "A" /\ selector.retired THEN "primary" ELSE "wrong"
Exclusive ==
    IF relay.status = "checking" /\ Health!ExclusiveRecheck
       /\ (IF second = "checked" THEN relay.b = "skipped" ELSE relay.b = "claimed")
    THEN "one" ELSE "wrong"
Opening == IF Done /\ watch.retired /\ route.submissions = 0 THEN "ready" ELSE "wrong"

\* The wait that selected A has ended. Its watch cannot outlive binding,
\* even though a later attempt can subscribe to this same destination.
BothRetired == route.phase = "Chosen" => selector.retired /\ watch.retired
=============================================================================
