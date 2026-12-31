----------------------------- MODULE LeaseHealth -----------------------------
EXTENDS Naturals, Sequences
CONSTANT Variant
ASSUME Variant \in {"correct", "last", "poison"}
\* The callback catches errors. Its transport stays pinned until it returns.
\* The independent ledger records outcomes, not the lease owner's decision.
VARIABLES outcomes, discard, borrower
vars == <<outcomes, discard, borrower>>
Init == outcomes = <<>> /\ discard = FALSE /\ borrower = "waiting"
Outcomes == {"provider", "local", "success"}

Send(outcome) ==
    /\ borrower = "waiting" /\ Len(outcomes) < 2
    /\ outcomes' = Append(outcomes, outcome)
    /\ discard' = CASE outcome = "provider" -> TRUE
                    [] outcome = "local" /\ Variant = "last" -> FALSE
                    [] outcome = "local" /\ Variant = "poison" -> TRUE
                    [] OTHER -> discard
    /\ UNCHANGED borrower

Borrow ==
    /\ borrower = "waiting" /\ Len(outcomes) > 0
    /\ borrower' = IF discard THEN "fresh" ELSE "same"
    /\ UNCHANGED <<outcomes, discard>>
Next == (\E outcome \in Outcomes : Send(outcome)) \/ Borrow
        \/ (borrower # "waiting" /\ UNCHANGED vars)
Spec == Init /\ [][Next]_vars /\ WF_vars(Next)
ProviderFailed == \E i \in 1..Len(outcomes) : outcomes[i] = "provider"
NeverRehabilitate == borrower = "same" => ~ProviderFailed
PreserveReuse == borrower = "fresh" => ProviderFailed

\* The callback finishes and another caller borrows. Both choices of
\* connection must remain available, depending on the callback's history.
BorrowerServed == <>(borrower # "waiting")
==============================================================================
