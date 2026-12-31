---------------------------- MODULE ProbeCapture ----------------------------
\* One reader owns the settings monitor, a competing diagnostic needs those
\* settings before returning its turn. A preview need not own a Mailer operation.
CONSTANT Guard
ASSUME Guard \in BOOLEAN
\* Override only in the protection and restoration controls. Ordinary replays still use Guard.
ExitFault == "none"
VARIABLES callback, check, nested, inner, marked, later
vars == <<callback, check, nested, inner, marked, later>>
Init == /\ callback = "outside" /\ check = "free" /\ nested = "absent"
        /\ inner = "absent" /\ marked = FALSE /\ later = "absent"
Capture == /\ callback = "outside"
           /\ callback' = "reading" /\ marked' = Guard
           /\ UNCHANGED <<check, nested, inner, later>>

\* An inner copy may return or throw. Both paths must leave the outer reader protected.
EnterInner == /\ callback = "reading" /\ nested = "absent" /\ inner = "absent"
              /\ inner' = "active"
              /\ marked' = (marked /\ ExitFault # "gap")
              /\ UNCHANGED <<callback, check, nested, later>>
LeaveInner == /\ inner = "active" /\ inner' \in {"returned", "failed"}
              /\ marked' = (Guard /\ ExitFault # "inner")
              /\ UNCHANGED <<callback, check, nested, later>>

Acquire == /\ check = "free" /\ check' = "held" /\ nested # "running"
           /\ UNCHANGED <<callback, nested, inner, marked, later>>
Verify == /\ check = "held" /\ callback # "reading"
          /\ check' = "done" /\ UNCHANGED <<callback, nested, inner, marked, later>>
Reenter == /\ callback = "reading" /\ nested = "absent"
           /\ nested' = IF marked THEN "refused" ELSE "waiting"
           /\ UNCHANGED <<callback, check, inner, marked, later>>
Borrow == /\ nested = "waiting" /\ check # "held" /\ nested' = "running"
          /\ UNCHANGED <<callback, check, inner, marked, later>>
Done == /\ nested = "running" /\ nested' = "finished"
        /\ UNCHANGED <<callback, check, inner, marked, later>>
Return == /\ callback = "reading" /\ inner # "active" /\ nested \in {"absent","refused","finished"}
          /\ callback' = "returned" /\ marked' = (ExitFault = "sticky")
          /\ UNCHANGED <<check, nested, inner, later>>
CheckAgain == /\ callback = "returned" /\ later = "absent"
              /\ later' = IF marked THEN "refused" ELSE "allowed"
              /\ UNCHANGED <<callback, check, nested, inner, marked>>
Step == Capture \/ Acquire \/ Verify \/ Reenter \/ Borrow \/ Done \/ Return
        \/ EnterInner \/ LeaveInner \/ CheckAgain
Run == Init /\ [][Step]_vars /\ WF_vars(Step)
Completes == <>(check = "done" /\ callback = "returned" /\ later = "allowed")
NoCycle == ~(callback = "reading" /\ nested = "waiting" /\ check = "held")
NoReentry == nested \in {"absent","refused"}
ReaderReleased == later # "refused"
ReaderProtected == callback = "reading" => marked
NoHeldReentry == [][~(inner = "active" /\ check = "held" /\ nested = "absent" /\ nested' = "refused")]_vars
NoInsideCopy == ~(inner = "active" /\ nested = "refused")
\* Keep the after-failure witness distinct from a call during the copy.
AfterCopy == inner = "active" => nested = "absent"
NoNestedReturn == ~(inner = "failed" /\ nested = "refused" /\ later = "allowed")
\* Only the witness asks the other reader to own the lock at re-entry.
\* The ordinary progress check still explores both acquisition orders.
Overlap == /\ (nested # "absent" => check # "free")
           /\ (check = "done" => callback = "returned")
NoSuccessfulOverlap == ~(nested = "refused" /\ callback = "returned" /\ check = "done")
=============================================================================
