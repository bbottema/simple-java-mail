------------------------- MODULE Replay -------------------------
\* Apply the production specifications' actions. The schedule controls only
\* the environment and barriers. Keep observations even when paths reconverge.
EXTENDS AlarmInstallation

Place == CASE held = {"listener"} /\ admitted = {} -> "held"
           [] held = {} /\ admitted = {"listener"} -> "sending"
           [] held = {} /\ admitted = {} -> "free"
           [] OTHER -> "inconsistent"
Listener == registration \o "/" \o Place

\* Use the holder's identity to observe the FIFO winner, never to choose it.
Winner == IF held = {"listener"} THEN "listener"
          ELSE IF held = {"direct"} THEN "direct" ELSE "none"
AllocateNext == \E c \in {"listener","direct"} : Allocate(c)
ReturnNext == \E c \in {"listener","direct"} : ReturnUnused(c)

NoHolds == IF held = {} THEN "free" ELSE "held"
Reserved == IF held = {"direct"} THEN "held" ELSE "free"
Balance == (IF draining THEN "draining/" ELSE "open/") \o Reserved
FirstDecision == IF draining THEN "revoked" ELSE "released"
Reply == CASE alarm = "closed" -> "mailer-closed"
           [] alarm = "rejected" -> "scheduler-rejected"
           [] OTHER -> alarm
AlarmState == Reply \o "/" \o Reserved
==================================================================
