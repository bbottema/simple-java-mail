----------------------------- MODULE RetryGuard -----------------------------
EXTENDS SendRetry
\* A blocking close is refused only while this operation still owns the
\* corresponding scope. A decorator can re-enter before or after task.run().
CloseStatus == IF handoff.calledClose \in send.owners /\ handoff.calledClose \in handoff.guards
               THEN "guarded" ELSE "closed"
AfterClose == IF send.owners = {} THEN "closed" ELSE "guarded"
GuardResult == CASE send.result = "Result" /\ send.receipt = "Accepted" -> "accepted"
                 [] send.result = "ResumeFailed" /\ send.receipt = "Temporary" -> "rejected-451"
                 [] OTHER -> "unexpected"
=============================================================================
