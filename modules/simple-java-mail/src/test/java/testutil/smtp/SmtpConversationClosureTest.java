package testutil.smtp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertThrows;

@Timeout(5)
class SmtpConversationClosureTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void acceptsPeerEofOrReset(final boolean reset) throws Exception {
        try (ServerSocket listener = listener();
             Socket client = new Socket(listener.getInetAddress(), listener.getLocalPort());
             Socket accepted = listener.accept();
             SmtpConversation peer = new SmtpConversation(accepted)) {
            if (reset) {
                client.setSoLinger(true, 0);
            }
            client.close();
            peer.expectClosed();
        }
    }

    @Test
    void aSilentPeerStillTimesOut() throws Exception {
        try (ServerSocket listener = listener();
             Socket client = new Socket(listener.getInetAddress(), listener.getLocalPort());
             Socket accepted = listener.accept();
             SmtpConversation peer = new SmtpConversation(accepted)) {
            peer.setReadTimeoutMillis(100);
            assertThrows(SocketTimeoutException.class, peer::expectClosed);
        }
    }

    @Test
    void unexpectedSmtpDataStillFails() throws Exception {
        try (ServerSocket listener = listener();
             Socket client = new Socket(listener.getInetAddress(), listener.getLocalPort());
             Socket accepted = listener.accept();
             SmtpConversation peer = new SmtpConversation(accepted)) {
            client.getOutputStream().write("MAIL FROM:<unexpected@example.test>\r\n".getBytes(StandardCharsets.US_ASCII));
            client.getOutputStream().flush();
            assertThrows(AssertionError.class, peer::expectClosed);
        }
    }

    @Test
    void localFixtureClosureIsNotEvidenceOfPeerClosure() throws Exception {
        try (ServerSocket listener = listener();
             Socket client = new Socket(listener.getInetAddress(), listener.getLocalPort());
             Socket accepted = listener.accept();
             SmtpConversation peer = new SmtpConversation(accepted)) {
            peer.close();
            assertThrows(SocketException.class, peer::expectClosed);
        }
    }

    private static ServerSocket listener() throws Exception {
        final ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        listener.setSoTimeout(2000);
        return listener;
    }
}
