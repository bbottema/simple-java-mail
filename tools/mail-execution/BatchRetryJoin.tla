------------------------- MODULE BatchRetryJoin -------------------------
\* The second email is refused on C. The same worker waits, retaining C's
\* connection and B's participation. No retry is queued on another executor.
EXTENDS RetainedScope, FiniteSets
CONSTANT Fault
ASSUME Fault \in {"none", "ends", "report"}
VARIABLES phase, calls, receipt, outcome, limited, guards, reports
Provider == INSTANCE ProviderEvidence WITH Variant <- "correct", Attempts <- 2
evidence == <<phase, calls, receipt, outcome, limited>>
local == <<guards, reports>>
allVars == <<scopeVars, evidence, local>>
BeginJoin ==
    /\ ScopeInit /\ Provider!EvidenceInit
    /\ guards = {} /\ reports = 0

Batch == BeginBatch /\ UNCHANGED <<evidence, local>>
First ==
    /\ AcceptFirst /\ reports' = reports + 1
    /\ UNCHANGED <<evidence, guards>>
CloseBetween ==
    /\ DrainMiddle
    /\ UNCHANGED <<evidence, local>>
ChooseNext == SelectNext /\ UNCHANGED <<evidence, local>>
Retain == ReleasePrior /\ UNCHANGED <<evidence, local>>
Read ==
    /\ ReadNext /\ guards' = {"A", "B", "C"}
    /\ UNCHANGED <<evidence, reports>>
Enter ==
    /\ scope.phase = "second" /\ calls = 0 /\ Provider!Enter
    /\ UNCHANGED <<scopeVars, local>>
Refuse ==
    /\ calls = 1 /\ Provider!Reply("451") /\ UNCHANGED <<scopeVars, local>>
Wait ==
    /\ calls = 1 /\ Provider!Release(TRUE)
    /\ guards' = IF Fault = "ends" THEN {"A", "C"} ELSE guards
    /\ UNCHANGED <<scopeVars, reports>>

\* An external close waits for the admitted scope. A self-close on this
\* worker must fail immediately even when someone else is already draining.
AtWait == phase = "lookup" /\ calls = 1
AtReport == reports = 2 /\ scope.phase # "done"
CloseDuring ==
    /\ ~scope.draining /\ (AtWait \/ AtReport)
    /\ scope' = [scope EXCEPT !.draining = TRUE]
    /\ UNCHANGED <<evidence, local>>
Cancel ==
    /\ AtWait /\ Provider!BeforeEntry("cancel") /\ UNCHANGED <<scopeVars, local>>
Resume ==
    /\ AtWait /\ Provider!Enter /\ UNCHANGED <<scopeVars, local>>
Accept ==
    /\ calls = 2 /\ Provider!Reply("ACCEPTED") /\ UNCHANGED <<scopeVars, local>>
Reject ==
    /\ calls = 2 /\ Provider!Reply("550") /\ UNCHANGED <<scopeVars, local>>
Release ==
    /\ calls = 2 /\ Provider!Release(TRUE) /\ UNCHANGED <<scopeVars, local>>
Report ==
    /\ phase = "done" /\ scope.phase = "second"
    /\ IF outcome = "success" THEN AcceptNext ELSE scope' = [scope EXCEPT !.phase = "stopped"]
    /\ reports' = reports + 1
    /\ guards' = IF Fault = "report" THEN {} ELSE guards
    /\ UNCHANGED evidence
Leave ==
    /\ scope.draining /\ Finish /\ guards' = {}
    /\ UNCHANGED <<evidence, reports>>

Closed == scope.phase = "done"
Advance ==
    \/ Batch \/ First \/ CloseBetween \/ ChooseNext \/ Retain \/ Read \/ Enter
    \/ Refuse \/ Wait \/ CloseDuring \/ Cancel \/ Resume \/ Accept \/ Reject \/ Release
    \/ Report \/ Leave
    \/ Closed /\ UNCHANGED allVars
Run == BeginJoin /\ [][Advance]_allVars /\ WF_allVars(Advance)
Drains == <>Closed
MiddleGuard == AtWait => "B" \in guards
Safe ==
    /\ Provider!FreshEntry /\ Provider!RetryOnlyRefusal /\ OnlyUntouched /\ ReplacementReleased
    /\ reports <= 2 /\ calls <= 2
    /\ (calls > 0 /\ ~Closed => scope.open = {"C"})
    /\ (outcome = "cancelled" => calls = 1 /\ receipt = "451")
    /\ (Closed => reports = 2 /\ guards = {} /\ (Len(scope.sent) = 2 <=> outcome = "success"))

AtGap == IF reports = 1 /\ calls = 0 THEN "first" ELSE "wrong"
Guarded == IF "B" \in guards THEN "guarded" ELSE "unguarded"
Closing == IF scope.draining /\ ~Closed /\ scope.open = {"C"} THEN "waiting" ELSE "closed"
Terminal ==
    (IF Closed /\ reports = 2 THEN outcome \o "/" \o receipt ELSE "lost")
    \o (IF calls = 1 THEN "/2" ELSE "/3")
\* The second email keeps the entire route on its worker through the
\* inline report, including cancellation and a permanent second refusal.
RetainedOwners ==
    scope.phase \in {"second","sent","stopped"} => guards = {"A","B","C"}
=============================================================================
