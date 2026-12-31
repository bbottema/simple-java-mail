---------------------- MODULE ProviderEvidence ----------------------
\* Can a failed retry retain the right SMTP facts? The application controls
\* lookup, provider replies and cleanup. Only provider entry replaces evidence.
EXTENDS Naturals, Sequences
CONSTANT Variant, Attempts
VARIABLES phase, calls, receipt, outcome, limited
evidenceVars == <<phase, calls, receipt, outcome, limited>>
EvidenceInit ==
    /\ phase = "lookup" /\ calls = 0 /\ receipt = "none"
    /\ outcome = "pending" /\ limited = FALSE

Limit ==
    /\ phase = "lookup" /\ calls = 0 /\ ~limited
    /\ limited' = TRUE /\ UNCHANGED <<phase, calls, receipt, outcome>>

\* An exception during adapter discovery may itself contain a receipt.
\* No new submission has begun. Never import that other message's facts.
BeforeEntry(kind) ==
    /\ phase = "lookup"
    /\ kind = "reconnect" => calls > 0
    /\ phase' = "done"
    /\ outcome' = IF kind = "cancel" THEN "cancelled" ELSE "failure"
    /\ receipt' = IF kind = "foreign" /\ Variant = "foreign" THEN "550"
                 ELSE IF Variant = "forget" THEN "none" ELSE receipt
    /\ UNCHANGED <<calls, limited>>

Enter ==
    /\ phase = "lookup" /\ calls < Attempts
    /\ phase' = "submitting" /\ calls' = IF limited /\ Variant = "uncounted" THEN calls ELSE calls + 1
    /\ receipt' = IF Variant = "stale" THEN receipt ELSE "none"
    /\ UNCHANGED <<outcome, limited>>

Reply(code) ==
    /\ phase = "submitting"
    /\ phase' = "cleanup"
    /\ receipt' = IF code = "none" THEN receipt ELSE IF Variant = "omit" THEN "none" ELSE code
    /\ UNCHANGED <<calls, outcome, limited>>

\* A failed cleanup after an accepted reply is the primary failure.
\* After refusal the original failure stays primary even if cleanup failed.
Release(clean) ==
    /\ phase = "cleanup"
    /\ LET retry == calls < Attempts /\ (clean \/ Variant = "ignoreCleanup")
                    /\ (receipt = "451" \/ (Variant = "replay" /\ receipt = "UNKNOWN"))
       IN /\ phase' = IF retry THEN "lookup" ELSE "done"
          /\ outcome' = IF retry THEN "pending"
                        ELSE IF receipt # "ACCEPTED" THEN "failure"
                        ELSE IF clean \/ Variant = "hide" THEN "success" ELSE "cleanup"
    /\ UNCHANGED <<calls, receipt, limited>>

Step ==
    \/ Limit \/ Enter
    \/ \E kind \in {"foreign", "cancel", "reconnect"} : BeforeEntry(kind)
    \/ \E code \in {"451", "ACCEPTED", "PARTIALLY_ACCEPTED", "UNKNOWN", "none"} : Reply(code)
    \/ \E clean \in BOOLEAN : Release(clean)
    \/ phase = "done" /\ UNCHANGED evidenceVars
Evidence == EvidenceInit /\ [][Step]_evidenceVars /\ WF_evidenceVars(Step)

OwnReceipt == receipt # "550"
FreshEntry == phase = "submitting" => receipt = "none"
RetryOnlyRefusal == phase = "lookup" /\ calls > 0 => receipt = "451"
CleanupStopsReplay == [][Release(FALSE) => phase' = "done"]_evidenceVars
AcceptanceSurvives == [][(phase = "cleanup" /\ receipt = "ACCEPTED" /\ phase' = "done")
    => receipt' = "ACCEPTED" /\ outcome' \in {"success","cleanup"}]_evidenceVars

\* A number of calls is observable in the independent provider. No private
\* send state is required to tell a retry from an untouched attempt.
Count == CASE calls = 0 -> "0" [] calls = 1 -> "1" [] calls = 2 -> "2" [] OTHER -> "3"
Terminal == phase = "done" /\ UNCHANGED evidenceVars
Result == Count \o "/" \o receipt \o "/" \o outcome

\* Discovery can stop a send, but it cannot count as another submission or
\* erase the last real refusal. A stop and a failed lookup have different causes.
LookupPreserves == [][\A kind \in {"foreign", "cancel", "reconnect"} :
    BeforeEntry(kind) =>
        /\ UNCHANGED <<calls, receipt>>
        /\ outcome' = (IF kind = "cancel" THEN "cancelled" ELSE "failure")]_evidenceVars
CountEntry == [][calls' = (IF phase = "lookup" /\ phase' = "submitting"
                            THEN calls + 1 ELSE calls)]_evidenceVars

\* Compare with the provider's input, even if a different legal reply would
\* also explain the resulting state.
ReplyRecorded == [][\A code \in {"451","ACCEPTED","PARTIALLY_ACCEPTED","UNKNOWN","none"} :
    Reply(code) => receipt' = code]_evidenceVars

\* Here a 451 stands for a retryable whole-envelope refusal, with room and
\* time left unless the configured attempt bound has been reached.
ReleaseDecision == [][\A clean \in BOOLEAN :
    Release(clean) =>
        /\ receipt' = receipt
        /\ (phase' = "lookup" <=> clean /\ receipt = "451" /\ calls < Attempts)
        /\ (phase' = "lookup" <=> outcome' = "pending")
        /\ (phase' = "done" /\ receipt # "ACCEPTED" => outcome' = "failure")
        /\ (receipt = "ACCEPTED" => outcome' = (IF clean THEN "success" ELSE "cleanup"))]_evidenceVars

\* Assume the finite provider and cleanup steps get to run and return.
EvidenceSettles == <>(phase = "done")
NoThirdReply == ~(calls = 3 /\ phase = "done" /\ limited /\ receipt = "ACCEPTED" /\ outcome = "success")
==============================================================================
