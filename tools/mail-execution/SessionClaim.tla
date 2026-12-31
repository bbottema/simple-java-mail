----------------------------- MODULE SessionClaim -----------------------------
EXTENDS Naturals
CONSTANT Rule
ASSUME Rule \in {"correct","reenter","sessionOnly","releaseFailure","remove"}

\* An overridable Properties method can start another build on the same
\* thread before a token write takes effect. An alias is a different
\* Session using the very same Properties. An independent build is allowed.
VARIABLES phase, where, inner, token, active, result, probe, restored, retry, retained
vars == <<phase,where,inner,token,active,result,probe,restored,retry,retained>>
Init ==
    /\ phase = "checking" /\ where \in {"same","alias","other"}
    /\ inner = "absent" /\ token = "absent" /\ active = {}
    /\ result \in {"built","rollback"} /\ retained = FALSE
    /\ probe = "absent" /\ restored = FALSE /\ retry = "absent"

Reserve ==
    /\ phase = "checking" /\ token = "absent" /\ phase' = "publishing"
    /\ UNCHANGED <<where,inner,token,active,result,probe,restored,retry,retained>>
Reenter ==
    /\ phase = "publishing" /\ inner = "absent"
    /\ LET conflict == where = "same" \/ (where = "alias" /\ Rule # "sessionOnly")
           claimed == where # "other" /\ inner' = "built"
       IN /\ inner' = IF conflict /\ Rule # "reenter" THEN "refused" ELSE "built"
          /\ token' = IF claimed THEN "inner" ELSE token
          /\ active' = IF claimed THEN {"inner"} ELSE {}
    /\ UNCHANGED <<phase,where,result,probe,restored,retry,retained>>
Write ==
    /\ phase = "publishing" /\ inner # "absent"
    /\ token' = "outer" /\ phase' = "claimed"
    /\ UNCHANGED <<where,inner,active,result,probe,restored,retry,retained>>

\* A nested builder could have changed the baseline. In that case the
\* outer builder fails validation and tries to roll its own changes back.
Configure ==
    /\ phase = "claimed"
    /\ IF result = "built" /\ "inner" \notin active
       THEN /\ phase' = "running" /\ active' = active \cup {"outer"}
       ELSE /\ phase' = "restoring" /\ UNCHANGED active
    /\ UNCHANGED <<where,inner,token,result,probe,restored,retry,retained>>
\* A supplied remover may call back or throw after deleting the token.
\* Keep the in-progress reservation until the change returns.
Remove ==
    /\ phase \in {"running","restoring"} /\ phase' = "removing"
    /\ token' = "absent"
    /\ UNCHANGED <<where,inner,active,result,probe,restored,retry,retained>>
Restore ==
    /\ phase = "removing" /\ active' = active \ {"outer"}
    \* Successful deletion, failed deletion with marker restored, or a
    \* second exception before the marker could be put back.
    /\ phase' \in {"clean","unresolved"}
    /\ restored' = (phase' = "clean")
    /\ token' \in IF restored' THEN {"absent"} ELSE {"outer","absent"}
    /\ retained' = (~restored' /\ token' = "absent" /\ ~(Rule = "releaseFailure" /\ result = "rollback"))
    /\ UNCHANGED <<where,inner,result,probe,retry>>

\* One later constructor checks whether the Session is available. If it
\* enters after rollback, close that builder before trying a final reuse.
CheckOwner ==
    /\ phase \in {"running","restoring","removing","clean","unresolved"} /\ probe = "absent"
    /\ probe' = IF token = "absent" /\ ~retained /\ (phase # "removing" \/ Rule = "remove") THEN "built" ELSE "refused"
    /\ token' = IF probe' = "built" THEN "third" ELSE token
    /\ active' = IF probe' = "built" THEN active \cup {"third"} ELSE active
    /\ UNCHANGED <<phase,where,inner,result,restored,retry,retained>>
Close ==
    /\ phase = "clean" /\ probe # "absent"
    /\ phase' = "retired" /\ token' = "absent"
    /\ active' = active \ {"outer","third"}
    /\ UNCHANGED <<where,inner,result,probe,restored,retry,retained>>
Again ==
    /\ phase = "retired" /\ retry = "absent" /\ retry' = IF token = "absent" THEN "built" ELSE "refused"
    /\ UNCHANGED <<phase,where,inner,token,active,result,probe,restored,retained>>

Step == Reserve \/ Reenter \/ Write \/ Configure \/ Remove \/ Restore \/ CheckOwner \/ Close \/ Again
Run == Init /\ [][Step]_vars /\ WF_vars(Step)
Protected ==
    /\ (phase \in {"claimed","running","restoring"} => token = "outer")
    /\ (phase = "unresolved" => token = "outer" \/ retained)
FirstClaim == [][(probe = "absent" /\ probe' # "absent") =>
    probe' = IF phase = "clean" THEN "built" ELSE "refused"]_vars
Exclusive == "third" \in active => active = {"third"} /\ restored
ClaimScope == inner # "absent" => (inner = "refused" <=> where # "other")
Finishes == <>((phase = "unresolved" /\ probe = "refused") \/ (phase = "retired" /\ retry = "built"))
NoReuseAfterRollback == ~(where = "alias" /\ result = "rollback" /\ restored /\ retry = "built")
NoCleanClaim == ~(where = "alias" /\ result = "rollback" /\ inner = "refused" /\ phase = "clean" /\ probe = "built")
MissingMarker(outcome) ==
    result = outcome /\ phase = "unresolved" /\ token = "absent" /\ retained
    /\ probe = "absent" /\ probe' = "refused"
NoLostMarkerOnClose == [][~MissingMarker("built")]_vars
NoLostMarkerOnRollback == [][~MissingMarker("rollback")]_vars
=============================================================================
