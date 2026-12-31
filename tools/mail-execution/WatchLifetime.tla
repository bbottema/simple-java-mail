----------------------------- MODULE WatchLifetime -----------------------------
\* The first snapshot may stall before or after a second inspection is
\* requested. A failed switch still needs both the fallback opening and
\* the primary recovery signal. No wall clock or recheck ownership here.
CONSTANT Variant
VARIABLE watch
watchVars == <<watch>>
Init == watch = [phase |-> "new", subscription |-> "none", retired |-> FALSE,
                 answer |-> "none", peer |-> "absent", recovery |-> "none"]

Begin ==
    /\ watch.phase = "new"
    /\ watch' = [watch EXCEPT !.phase = "reading", !.subscription = "owner"]

Recheck ==
    /\ watch.phase = "reading" /\ ~watch.retired
    /\ watch' = [watch EXCEPT !.phase = "refreshing"]

JoinPeer ==
    /\ watch.phase \in {"reading","refreshing","failed","settled"} /\ watch.peer = "absent"
    /\ watch' = [watch EXCEPT !.peer = watch.subscription]

Retire ==
    /\ watch.phase # "new" /\ ~watch.retired
    /\ watch' = [watch EXCEPT !.retired = TRUE, !.subscription = "none"]

Replace ==
    /\ watch.retired /\ watch.subscription = "none"
    /\ watch' = [watch EXCEPT !.subscription = "replacement"]

\* A late reply cannot publish on behalf of the next watch.
Answer ==
    /\ watch.phase \in {"reading","refreshing"}
    /\ watch' = [watch EXCEPT !.phase = "settled",
         !.answer = IF watch.retired /\ Variant # "late" THEN "discarded" ELSE "available"]

SwitchRoute ==
    /\ watch.phase = "settled" /\ ~watch.retired /\ watch.recovery = "none"
    /\ watch' = [watch EXCEPT !.phase = "switching"]

FailRead ==
    /\ watch.phase = "switching" /\ ~watch.retired
    /\ watch' = [watch EXCEPT !.phase = "failed",
                 !.subscription = IF Variant = "lost" THEN "none" ELSE @]

Recover ==
    /\ watch.phase = "failed" /\ ~watch.retired
    /\ watch' = [watch EXCEPT !.phase = "settled", !.recovery = watch.subscription]

Next == Begin \/ Recheck \/ JoinPeer \/ Retire \/ Replace \/ Answer
        \/ SwitchRoute \/ FailRead \/ Recover
        \/ (watch.retired /\ UNCHANGED watchVars)
Watch == Init /\ [][Next]_watchVars
SubscriptionsLive == (watch.phase # "new" /\ ~watch.retired) <=> (watch.subscription = "owner")
NoRetiredReply == [][(watch.retired /\ Answer) => watch'.answer = "discarded"]_watchVars
\* A connected subscription must still deliver its signals. Check the
\* owner at the time of the event, even if a replacement follows.
AnswerEnabled == watch.phase \in {"reading","refreshing"} => ENABLED Answer
WatchDelivery == [][
    /\ (Answer /\ ~watch.retired => watch'.answer = "available")
    /\ (JoinPeer => watch'.peer = watch.subscription)
    /\ (Recover => watch'.recovery = "owner")
    /\ (Replace => watch'.subscription = "replacement")
]_watchVars
Detached == IF watch.subscription = "owner" THEN "signalled" ELSE "quiet"
Available == IF watch.subscription = "replacement" THEN "available" ELSE "blocked"
==================================================================================
