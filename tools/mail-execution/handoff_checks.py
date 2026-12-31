"""Review the short Java decisions that the model treats as indivisible.

Inspect only the named methods. A new helper here deserves a decision about
whether it can wait, even if it lives outside the current source inventory.
Bytecode order is a change detector. Replay checks the path actually taken.
"""
import re
import subprocess

from execution_trace import require

PACKAGE = "org.simplejavamail.mailer.internal."
INTERNAL = PACKAGE.replace(".", "/")

# Keep monitor entries and calls in bytecode order. javac emits a second
# Scope.close for the exceptional path. Both paths must release the scope.
DECISIONS = {
    "MailSendExecutor.submitConnectionCheck": (
        'MailSendExecutor$PendingCheck."<init>" MailSendExecutor$ConnectionCheck."<init>" '
        'java/util/concurrent/ExecutorService.execute MailSendExecutor$ConnectionCheck.claim'),
    "MailSendExecutor$ConnectionCheck.claim": "java/util/concurrent/atomic/AtomicReference.getAndSet",
    "MailSendExecutor$ConnectionCheck.run": (
        "claim java/util/concurrent/CompletableFuture.isDone java/util/function/Supplier.get "
        "java/util/concurrent/CompletableFuture.complete java/util/concurrent/CompletableFuture.completeExceptionally"),
    "MailSendExecutor$ConnectionCheck.workerUnavailable": "claim java/util/concurrent/CompletableFuture.completeExceptionally",
    "SmtpConnectionProbe.connect": (
        "checkInterrupted OAuth2AccessTokenResolver.captureAccessTokenProvider checkInterrupted jakarta/mail/Transport.connect "
        "java/util/function/Supplier.get credentialFailure checkInterrupted jakarta/mail/Transport.connect"),
    "SmtpConnectionProbe.checkInterrupted": "SmtpProbeRequest$Interruption.observe",
    "SmtpProbeRequest$Interruption.observe": "java/lang/Thread.isInterrupted",
    # javac emits the finally observation on both the normal and exceptional return.
    "SmtpProbeRequest$Interruption.read": "observe java/util/function/Supplier.get observe observe",
    "SmtpProbeRequest$Interruption.close": "java/lang/Thread.isInterrupted java/lang/Thread.interrupt",
    "SmtpConnectionProbe$ProbeAuthenticator.getPasswordAuthentication": (
        'SmtpConnectionProbe.checkInterrupted SmtpProbeRequest$Interruption.read SmtpProbeRequest$Interruption.read '
        'SmtpConnectionProbe.checkInterrupted getRequestingPort getDefaultUserName '
        'jakarta/mail/URLName."<init>" jakarta/mail/Session.getPasswordAuthentication SmtpConnectionProbe.checkInterrupted '
        'getRequestingSite getRequestingPort getRequestingProtocol getRequestingPrompt getDefaultUserName '
        'jakarta/mail/Session.requestPasswordAuthentication SmtpConnectionProbe.checkInterrupted SmtpConnectionProbe.credentialFailure'),
    # Only an admitted check owes shutdown a return. A Thread override can call close()
    # at the first interruption read, before the ordinary exchange has started.
    "MailerImpl.withConnectionCheck": (
        "ensureConnectionTestAllowed MailSendOperations.rejectNestedConnectionCheck "
        "monitor MailSendOperations.tryOpenScope SmtpProbeRequest$Interruption.observe java/util/Objects.requireNonNull "
        "MailSendOperations.withinOperation java/lang/Boolean.booleanValue ensureConnectionTestAllowed "
        "MailSendOperations.withinOperation MailSendOperations$Scope.close MailSendOperations$Scope.close"),
    "MailerImpl.ensureConnectionTestAllowed": "MailSendOperations.isClosing",
    # A settings lookup and the first attempt to start a reporter can both run application code.
    "MailerImpl.withOpenConnection": (
        'org/simplejavamail/internal/util/Preconditions.verifyNonnull validateDeadlineSupport MailSendOperations.openScope '
        'usesSmtpConnection FailoverSharedSends."<init>" FailoverSharedSends.withOpenConnection '
        'MailSendOperations$Scope.close MailSendOperations.withinOperation '
        'org/simplejavamail/api/mailer/config/OperationalConfig.isTransportModeLoggingOnly '
        'SendMailsWithOpenConnectionClosure."<init>" SendMailsWithOpenConnectionClosure.runOpenConnectionCallback '
        'MailSendOperations$Scope.close MailSendOperations$Scope.close'),
    "MailSendOperation.reportUnstarted": (
        "MailSendRetryCoordinator$Ticket.withdraw java/lang/RuntimeException.addSuppressed withinParticipants"),
    "MailSendOperation.withinParticipants": "MailSendOperations.withinOperation",
    # A standalone copy need not have an active operation. Neither normal nor exceptional exit may leak the guard.
    "MailSendOperations.whileReadingSessionSettings": (
        "java/lang/ThreadLocal.get java/util/function/Supplier.get java/lang/ThreadLocal.set "
        "java/util/function/Supplier.get java/lang/ThreadLocal.remove java/lang/ThreadLocal.remove"),
    "DeliveryRoute.capture": "MailSendOperations.whileReadingSessionSettings",
    "RehearsalSessionContext.captureProperties": (
        "MailSendOperations.whileReadingSessionSettings java/util/Properties.remove SessionBasedEmailToMimeMessageConverter.removeSendingContext"),
    "MailerImpl.intendedEnvelope": (
        "RehearsalSessionContext.capture EmailSendingAllowance.resolveIntendedRecipients SessionBasedEmailToMimeMessageConverter.deliveryEnvelope"),
    "MailSendOperations.rejectNestedConnectionCheck": (
        'org/simplejavamail/api/internal/batchsupport/PoolCallbackScope.isActive java/lang/IllegalStateException."<init>" '
        'org/simplejavamail/api/internal/batchsupport/PoolLeaseScope.isActive java/lang/IllegalStateException."<init>" '
        'java/lang/ThreadLocal.get java/lang/IllegalStateException."<init>" '
        'java/lang/ThreadLocal.get java/lang/IllegalStateException."<init>"'),
    "MailSendOperations.tryOpenScope": "enter",
    "MailSendOperations.enter": "synchronized isClosing",
    "MailSendOperations.isClosing": "MailSendAdmission.isClosed",
    "MailSendAdmission.isClosed": "",
    "MailSendOperations$Scope.close": "MailSendOperations.finished",
    "MailSendOperations.finished": "monitor claimCleanup finishShutdown",
    "MailSendOperations.claimCleanup": "",
    # The destination may have stopped while returning its scope. Read the stored
    # observation first, then sample the worker once to distinguish a newly seen stop.
    "SmtpProbeRequest$Interruption.wasObserved": "",
    "DeliveryRoute.probe": (
        "MailerImpl.withConnectionCheck SmtpProbeRequest$Interruption.wasObserved "
        "SmtpProbeRequest$Interruption.observe java/lang/Boolean.valueOf java/util/function/BiFunction.apply"),
    # Returning the final destination does not release the initiating scope. Only after
    # inspectAllRoutes returns can the caller check interruption for the aggregate.
    "MailerImpl.inspectAllRoutes": (
        "MailSendOperations.rejectNestedConnectionCheck MailSendOperations.tryOpenScope "
        "MailSendOperations.withinOperation MailSendOperations$Scope.close MailSendOperations$Scope.close"),
    "SmtpProbeRequest.all": (
        'SmtpProbeRequest$Interruption."<init>" MailerImpl.inspectAllRoutes SmtpProbeRequest$Interruption.observe '
        'SmtpProbeRequest$Aggregate."<init>" SmtpProbeRequest$Interruption.close SmtpProbeRequest$Interruption.close'),
    # A callback can lose its place before entry. The final check and transfer
    # run under the same admission monitor, including the expiry check.
    "CapacityInvocation.entryRefusal": (
        "CapacityRegistrationImpl.decisions monitor CapacityRegistrationImpl.mailer MailerImpl.operations "
        "MailSendOperations.isClosing MailSendAdmission$Place.availableForEntry CapacityRegistrationImpl.wakeGeneration"),
    "CapacityRegistrationImpl.decisions": "",
    "CapacityRegistrationImpl.mailer": "",
    "CapacityRegistrationImpl.wakeGeneration": "",
    "MailerImpl.operations": "",
    "MailSendAdmission$Place.availableForEntry": (
        "java/util/function/LongSupplier.getAsLong releaseUnderLock"),
}

# The captured route is an immutable list. Ignore its iteration, exception construction
# and suppression, lambda creation and JVM thread lookups. Keep unknown helper calls.
INCIDENTAL = {
    "java/lang/Thread.currentThread", "java/lang/Thread.holdsLock", "java/lang/Throwable.addSuppressed",
    "java/util/List.iterator", "java/util/Iterator.hasNext", "java/util/Iterator.next",
    'java/util/concurrent/CancellationException."<init>"', 'java/lang/AssertionError."<init>"',
    'MailerImpl$ConnectionCheckClosed."<init>"', 'MailSendOperations$Scope."<init>"',
}


def read_decisions(output):
    owner = method = None
    observed = {}
    for line in output.splitlines():
        declaration = re.match(r"^\S.*\bclass " + re.escape(PACKAGE) + r"([\w$]+)", line)
        if declaration:
            owner, method = declaration[1], None
            continue
        if not line.strip():
            method = None
        signature = re.match(r"^  \S.*? (\w+)\(", line)
        if signature:
            method = f"{owner}.{signature[1]}"
            if method in DECISIONS:
                require(method not in observed, f"ambiguous decision method {method}")
                observed[method] = ["synchronized"] if " synchronized " in line else []
            continue
        if method not in DECISIONS:
            continue
        opcode = re.match(r"^\s*\d+:\s+(monitorenter|invoke\w+)\b", line)
        if not opcode:
            continue
        if opcode[1] == "monitorenter":
            observed[method].append("monitor")
        elif opcode[1] != "invokedynamic":
            call = re.search(r"// (?:Interface)?Method (\S+?):\(", line)
            require(call, f"cannot read invocation in {method}: {line}")
            name = call[1].removeprefix(INTERNAL)
            if name not in INCIDENTAL:
                observed[method].append(name)
    return observed


def check_decisions(observed):
    for method, expected in DECISIONS.items():
        require(method in observed, f"missing compiled decision {method}")
        require(observed[method] == expected.split(),
                f"Review waits in {method} before accepting this change.\n"
                f"Expected: {expected}\nObserved: {' '.join(observed[method])}")


def verify_compiled_decisions(classes):
    owners = sorted({PACKAGE + key.split(".")[0] for key in DECISIONS})
    result = subprocess.run(["javap", "-J-Duser.language=en", "-p", "-c", "-classpath", str(classes), *owners],
                            capture_output=True, encoding="utf-8", errors="replace", timeout=45)
    require(result.returncode == 0, f"cannot inspect compiled handoffs: {result.stderr[:500]}")
    check_decisions(read_decisions(result.stdout))
