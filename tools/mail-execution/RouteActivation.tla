--------------------------- MODULE RouteActivation ---------------------------
EXTENDS Naturals
CONSTANT Fault
\* The parent borrows a Session. Its private child can start a worker once
\* registered. A second builder may try to claim the Session during rollback.
VARIABLES phase, parent, child, pool, warmed, failed, held, contender, registration
vars == <<phase, parent, child, pool, warmed, failed, held, contender, registration>>

Init ==
    /\ phase = "prepareChild" /\ parent = "new" /\ child = "new"
    /\ pool = "absent" /\ warmed = FALSE /\ failed = FALSE /\ held = TRUE /\ contender = "idle" /\ registration = "unchecked"

PrepareChild ==
    /\ phase = "prepareChild" /\ child' \in {"valid", "invalid"}
    /\ phase' = IF child' = "invalid" THEN IF Fault = "invalidBuild" THEN "built" ELSE "rollback"
                ELSE IF Fault = "early" THEN "registerChild" ELSE "prepareParent"
    /\ UNCHANGED <<parent, pool, warmed, failed, held, contender, registration>>
PrepareParent ==
    /\ phase = "prepareParent" /\ parent' \in {"valid", "invalid"}
    /\ phase' = IF parent' = "invalid" THEN "rollback" ELSE "checkRegistration"
    /\ UNCHANGED <<child, pool, warmed, failed, held, contender, registration>>
\* All local checks, including provider-owned pooling, precede the first publication.
CheckRegistration ==
    /\ phase = "checkRegistration" /\ registration' \in {"ready", "invalid"}
    /\ phase' = IF registration' = "ready" THEN "registerChild" ELSE "rollback"
    /\ UNCHANGED <<parent, child, pool, warmed, failed, held, contender>>
RegisterChild ==
    /\ phase = "registerChild" /\ pool' = "active" /\ phase' = "registerParent"
    /\ UNCHANGED <<parent, child, warmed, failed, held, contender, registration>>
Warm ==
    /\ pool = "active" /\ ~warmed /\ warmed' = TRUE
    /\ UNCHANGED <<phase, parent, child, pool, failed, held, contender, registration>>
StartParent ==
    /\ phase = "registerParent" /\ phase' = "built" /\ parent' = "started"
    /\ UNCHANGED <<child, pool, warmed, failed, held, contender, registration>>
FailParent ==
    /\ phase = "registerParent" /\ phase' = "rollback" /\ failed' = TRUE
    /\ UNCHANGED <<parent, child, pool, warmed, held, contender, registration>>
Retire ==
    /\ phase = "rollback" /\ pool = "active" /\ pool' = "draining"
    /\ UNCHANGED <<phase, parent, child, warmed, failed, held, contender, registration>>
Drain ==
    /\ pool = "draining" /\ pool' = "retired"
    /\ UNCHANGED <<phase, parent, child, warmed, failed, held, contender, registration>>
Restore ==
    /\ phase = "rollback" /\ (pool \in {"absent","retired"} \/ Fault = "release"
                              \/ (Fault = "restoreEarly" /\ pool = "draining"))
    /\ phase' = "restoring"
    /\ UNCHANGED <<parent, child, pool, warmed, failed, held, contender, registration>>
Release ==
    /\ phase = "restoring" /\ (Fault # "restoreEarly" \/ pool # "draining")
    /\ phase' = "released" /\ held' = FALSE
    /\ UNCHANGED <<parent, child, pool, warmed, failed, contender, registration>>
RestoreFails ==
    /\ phase = "restoring" /\ phase' = "protected"
    /\ UNCHANGED <<parent, child, pool, warmed, failed, held, contender, registration>>
ClaimAgain ==
    /\ contender = "idle"
    /\ contender' = IF ~held \/ (Fault = "reuse" /\ phase = "restoring") THEN "claimed" ELSE "refused"
    /\ UNCHANGED <<phase, parent, child, pool, warmed, failed, held, registration>>

Terminal == phase \in {"built", "released", "protected"}
Next == PrepareChild \/ PrepareParent \/ CheckRegistration \/ RegisterChild \/ Warm \/ StartParent \/ FailParent
        \/ Retire \/ Drain \/ Restore \/ Release \/ RestoreFails \/ ClaimAgain \/ (Terminal /\ UNCHANGED vars)
Run == Init /\ [][Next]_vars /\ WF_vars(Next)

PreparedBeforeRegistration == (pool # "absent" \/ warmed) => (parent \in {"valid","started"} /\ child = "valid" /\ registration = "ready")
BuiltRoute == phase = "built" => parent = "started" /\ child = "valid" /\ registration = "ready" /\ pool = "active"
RetireBeforeRestore == phase \in {"restoring", "protected", "released"} => pool \in {"absent","retired"}
NoRegistrationRefusal == ~(registration = "invalid" /\ phase = "released")
RetireBeforeRelease == ~held => pool \in {"absent", "retired"}
Exclusive == contender = "claimed" => phase = "released"
FailedRestoration == phase = "protected" => held
Completes == <>Terminal
NoWarmRollback == ~(failed /\ warmed /\ phase = "released")
NoWarmSuccess == ~(warmed /\ phase = "built")
NoRejectedParent == ~(parent = "invalid" /\ phase = "released")
NoLaterOwner == ~(phase = "released" /\ contender = "claimed")
=============================================================================
