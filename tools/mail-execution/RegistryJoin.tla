----------------------------- MODULE RegistryJoin -----------------------------
EXTENDS Naturals
CONSTANT Rule
ASSUME Rule \in {"correct","reenter","late","inversion","stale"}

\* The upstream pool registry and the facade's exact-Session map are
\* different observers. A key callback can reenter before a private
\* membership copy is published. With two registries, the member names
\* include their registry identity. Later is an ordinary subsequent call.
VARIABLES phase, where, inner, pool, sticky, captured, later, gate
vars == <<phase,where,inner,pool,sticky,captured,later,gate>>
Init ==
    /\ phase = "inspecting" /\ where \in {"same","differentKey","otherRegistry","throws","competing"}
    /\ inner = "absent" /\ pool = {"existing"} /\ sticky = pool
    /\ captured = {} /\ later = "none"
    /\ gate = IF where = "competing" THEN "inKey" ELSE "open"

\* A claim can hold the registry turn and invoke a key while the next
\* registration inspects a provider. The key asks for nonblocking shutdown.
\* Holding the facade monitor across the registry wait would block that
\* request. Admission is decided after the registry becomes available.
Inspect ==
    /\ phase = "inspecting" /\ phase' = "waiting"
    /\ UNCHANGED <<where,inner,pool,sticky,captured,later,gate>>
Shutdown ==
    /\ gate = "inKey" /\ ~(Rule = "inversion" /\ phase = "waiting")
    /\ gate' = "closing"
    /\ UNCHANGED <<phase,where,inner,pool,sticky,captured,later>>
ReturnKey ==
    /\ gate = "closing" /\ gate' = "sealed"
    /\ UNCHANGED <<phase,where,inner,pool,sticky,captured,later>>
Register ==
    /\ phase = "waiting" /\ gate \in {"open","sealed"}
    /\ IF gate = "sealed" /\ Rule # "stale"
       THEN /\ phase' = "refused" /\ UNCHANGED <<captured,pool>>
       ELSE /\ phase' = "publishing"
            /\ captured' = sticky \cup {"outer"}
            /\ pool' = IF Rule = "late" THEN pool \cup {"outer"} ELSE pool
    /\ UNCHANGED <<where,inner,sticky,later,gate>>

Reenter ==
    /\ phase = "publishing" /\ inner = "absent"
    /\ inner' = CASE where = "throws" -> "failed"
                  [] where = "otherRegistry" \/ Rule = "reenter" -> "registered"
                  [] OTHER -> "refused"
    /\ pool' = IF inner' = "registered" THEN pool \cup {"inner"} ELSE pool
    /\ sticky' = IF inner' = "registered" THEN sticky \cup {"inner"} ELSE sticky
    /\ UNCHANGED <<phase,where,captured,later,gate>>

Publish ==
    /\ phase = "publishing" /\ inner # "absent" /\ phase' = "published"
    /\ IF inner = "failed"
       THEN UNCHANGED <<pool,sticky>>
       ELSE /\ pool' = pool \cup {"outer"}
            /\ sticky' = IF where = "same" THEN captured ELSE captured \cup sticky
    /\ UNCHANGED <<where,inner,captured,later,gate>>

Independent ==
    /\ phase = "published" /\ phase' = "next"
    /\ later' = "registered"
    /\ pool' = pool \cup {"later"} /\ sticky' = sticky \cup {"later"}
    /\ UNCHANGED <<where,inner,captured,gate>>

Step == Inspect \/ Shutdown \/ ReturnKey \/ Register \/ Reenter \/ Publish \/ Independent
Run == Init /\ [][Step]_vars /\ WF_vars(Step)
CurrentAdmission ==
    /\ (phase = "refused" => gate = "sealed" /\ sticky = {"existing"} /\ pool = sticky)
    /\ (phase \in {"publishing","published","next"} => gate = "open")
OnlyIndependent == inner # "absent" =>
    CASE where = "throws" -> inner = "failed"
      [] where = "otherRegistry" -> inner = "registered"
      [] OTHER -> inner = "refused"
Membership == phase \in {"published","next"} =>
    /\ "existing" \in sticky /\ sticky = pool
    /\ ("outer" \in pool <=> where # "throws")
    /\ ("inner" \in pool <=> inner = "registered")
    /\ ("later" \in pool <=> later = "registered")
RegistrySettles == <>(IF where = "competing" THEN phase = "refused" ELSE phase = "next" /\ later = "registered")
NoIndependentRegistry == ~(where = "otherRegistry" /\ {"outer","inner","later"} \subseteq sticky)
==================================================================================
