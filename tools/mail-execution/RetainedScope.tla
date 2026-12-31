----------------------------- MODULE RetainedScope -----------------------------
EXTENDS Naturals, Sequences
CONSTANT Variant
ASSUME Variant \in {"correct", "move", "leak", "replace", "unguarded", "readmit", "allow"}

\* The initial selection is covered by Routing. Start with the one good
\* connection C after A and B have failed. In a chain, B owns a retained
\* scope. In a cluster B is a peer captured in the original membership.
VARIABLE scope
scopeVars == <<scope>>
ScopeInit ==
    scope = [phase |-> "opening", kind |-> "none", route |-> "C", sent |-> <<>>,
             gap |-> "unchanged", draining |-> FALSE, checked |-> FALSE, guarded |-> FALSE,
             closeFails |-> FALSE, next |-> "none", published |-> "C", open |-> {"C"}]

Begin(mode) ==
    /\ scope.phase = "opening"
    /\ scope' = [scope EXCEPT !.phase = "first", !.kind = mode]
BeginBatch == Begin("batch")
BeginCallback == Begin("callback")
BeginCluster == Begin("cluster")
AcceptFirst ==
    /\ scope.phase = "first"
    /\ scope' = [scope EXCEPT !.phase = "gap", !.sent = Append(@,scope.route)]

InGap == scope.phase = "gap"
Change(event) ==
    /\ InGap /\ scope.gap = "unchanged"
    /\ scope' = [scope EXCEPT !.gap = event]
Recover == scope.kind # "cluster" /\ Change("recover")
RecheckFails == scope.kind = "batch" /\ Change("unavailable")
OccupyPrimary == scope.kind = "cluster" /\ Change("busy")
DenyPeer == scope.kind = "cluster" /\ Change("denied")
ReplacePeer == scope.kind = "cluster" /\ Change("replaced")
DrainMiddle ==
    /\ InGap /\ scope.kind # "cluster" /\ ~scope.draining
    /\ scope' = [scope EXCEPT !.draining = TRUE]
FailRelease ==
    /\ InGap /\ scope.kind = "batch" /\ scope.gap = "recover" /\ ~scope.closeFails
    /\ scope' = [scope EXCEPT !.closeFails = TRUE]

\* Reconsider a destination before the iterator produces the next email.
\* The opening callback stays on C. Only a new traversal could visit B2.
Choose ==
    CASE scope.kind = "callback" /\ Variant # "move" -> scope.route
      [] scope.kind = "cluster" /\ scope.gap = "denied" /\ Variant # "allow" -> "denied"
      [] scope.kind = "cluster" /\ scope.gap = "busy" -> "B"
      [] scope.kind = "cluster" /\ scope.gap = "replaced" /\ Variant = "replace" -> "B2"
      [] scope.gap = "recover" /\ (scope.kind # "callback" \/ Variant = "move") -> "A"
      [] scope.kind = "batch" /\ scope.draining /\ scope.gap = "unavailable"
         /\ Variant = "readmit" -> "closed"
      [] OTHER -> scope.route

\* A failed primary still cannot start new work on a draining B.
\* A retained connection remains eligible for the already admitted work.
SelectNext ==
    /\ InGap
    /\ scope' = [scope EXCEPT !.next = Choose, !.phase = "selected",
                   !.open = IF Choose \in {"denied", "closed"} THEN @ ELSE @ \cup {Choose}]

\* The acquired candidate does not own the original participant scopes.
\* An attempt to close B from setup still runs on their stack.
DrainDuringSetup ==
    /\ scope.phase = "selected" /\ scope.kind = "batch" /\ scope.next = "A" /\ ~scope.draining
    /\ scope' = [scope EXCEPT !.draining = TRUE]
TrySelfClose ==
    /\ scope.phase = "selected" /\ scope.kind = "batch" /\ scope.next = "A" /\ ~scope.checked
    /\ scope' = [scope EXCEPT !.checked = TRUE, !.guarded = "C" \in scope.open /\ Variant # "unguarded"]

ReleasePrior ==
    /\ scope.phase = "selected"
    /\ LET rejected == scope.next \in {"denied", "closed"}
           changing == ~rejected /\ scope.next # scope.route
           failed == changing /\ scope.closeFails
       IN scope' = [scope EXCEPT
            !.phase = IF failed \/ rejected THEN "stopped" ELSE "ready",
            !.published = IF ~changing \/ (failed /\ Variant = "leak") THEN @ ELSE scope.next,
            !.route = IF changing THEN scope.next ELSE @,
            !.open = IF changing THEN @ \ {scope.route} ELSE @]
SelectIfNeeded == IF InGap THEN SelectNext ELSE UNCHANGED scopeVars

ReadNext ==
    /\ scope.phase = "ready"
    /\ scope' = [scope EXCEPT !.phase = "second"]
AcceptNext ==
    /\ scope.phase = "second"
    /\ scope' = [scope EXCEPT !.phase = "sent", !.sent = Append(@,scope.route)]
Finish ==
    /\ scope.phase \in {"stopped","sent"}
    /\ scope' = [scope EXCEPT !.phase = "done", !.open = @ \ {scope.published}]

ScopeNext ==
    \/ BeginBatch \/ BeginCallback \/ BeginCluster \/ AcceptFirst
    \/ Recover \/ RecheckFails \/ OccupyPrimary \/ DenyPeer \/ ReplacePeer \/ DrainMiddle \/ FailRelease
    \/ SelectNext \/ DrainDuringSetup \/ TrySelfClose \/ ReleasePrior \/ ReadNext \/ AcceptNext \/ Finish
    \/ scope.phase = "done" /\ UNCHANGED scopeVars

Scope == ScopeInit /\ [][ScopeNext]_scopeVars
CallbackStaysPinned == scope.kind = "callback" => scope.next \in {"none","C"}
ReplacementReleased == scope.phase = "done" => scope.open = {}
OriginalMembership == scope.next # "B2"
RecheckGuarded == scope.checked => scope.guarded
DrainingKeepsAdmission ==
    (scope.draining /\ scope.gap = "unavailable") => scope.next \in {"none","C"}
OnlyUntouched ==
    /\ Len(scope.sent) <= 2
    /\ (scope.phase \in {"ready","second","sent"} => scope.route \in scope.open)
    /\ (scope.phase \in {"gap","selected","stopped"} => scope.sent = <<"C">>)
    /\ (scope.phase = "sent" => scope.sent = <<"C",scope.route>>)
    /\ ((scope.next = "denied" \/ scope.closeFails) => Len(scope.sent) <= 1)

\* Closing an intermediate Mailer leaves the admitted batch intact.
\* A refusal or a failed release still prevents the second read.
RetainedContinuation ==
    [][scope.phase = "selected" /\ scope'.phase # "selected" =>
           scope'.phase = IF scope.next = "denied" \/ scope.closeFails THEN "stopped" ELSE "ready"]_scopeVars

FirstRelay == Head(scope.sent)
DrainStatus == IF scope.draining /\ "C" \in scope.open THEN "waiting" ELSE "closed"
GuardStatus == IF scope.guarded THEN "guarded" ELSE "unguarded"
ContinueIfReady == IF scope.phase = "ready" THEN ReadNext ELSE UNCHANGED scopeVars
SubmitIfRead == IF scope.phase = "second" THEN AcceptNext ELSE UNCHANGED scopeVars
NextResult == IF scope.phase = "stopped" THEN IF scope.closeFails THEN "cleanup" ELSE scope.next
              ELSE scope.sent[2]
ReleaseStatus == IF scope.open = {} THEN "released" ELSE "leaked"
\* In these two cluster cases A is full with B available, or B's
\* refusal forbids carrying on. A replacement registration is never B.
ClusterChoice ==
    /\ (scope.gap = "denied" => scope.next \in {"none","denied"})
    /\ (scope.gap = "busy" => scope.next \in {"none","B"})
    /\ (scope.gap = "replaced" => scope.next \in {"none","C"})
=============================================================================
