---------------------------- MODULE DaemonCleanup ----------------------------
\* The keys are entry identities. A profile can be reused before its old
\* Mailer finishes closing. Freezing stores the exact closed futures to join.
FreezeSet(owned, lookup, forgetRemoved) == IF forgetRemoved THEN lookup ELSE owned
ForceRetirement(lookup, entry) == lookup \ {entry}
CompleteCleanup(owned, entry) == owned \ {entry}
AwaitingCleanup(frozen, completed) == frozen \ completed
CleanupJoined(frozen, completed) == AwaitingCleanup(frozen, completed) = {}
=============================================================================
