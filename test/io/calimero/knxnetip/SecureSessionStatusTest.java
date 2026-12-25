/*
    Calimero 3 - A library for KNX network access
    Copyright (c) 2026 B. Malinowsky

    This program is free software; you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation; either version 2 of the License, or
    (at your option) any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program; if not, write to the Free Software
    Foundation, Inc., 59 Temple Place, Suite 330, Boston, MA  02111-1307  USA

    Linking this library statically or dynamically with other modules is
    making a combined work based on this library. Thus, the terms and
    conditions of the GNU General Public License cover the whole
    combination.

    As a special exception, the copyright holders of this library give you
    permission to link this library with independent modules to produce an
    executable, regardless of the license terms of these independent
    modules, and to copy and distribute the resulting executable under terms
    of your choice, provided that you also meet, for each linked independent
    module, the terms and conditions of the license of that module. An
    independent module is a module which is not derived from or based on
    this library. If you modify this library, you may extend this exception
    to your version of the library, but you are not obligated to do so. If
    you do not wish to do so, delete this exception statement from your
    version.
*/

package io.calimero.knxnetip;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.Key;
import java.security.KeyPair;
import java.security.interfaces.XECPublicKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import io.calimero.CloseEvent;
import io.calimero.FrameEvent;
import io.calimero.IndividualAddress;
import io.calimero.KNXListener;
import io.calimero.KNXTimeoutException;
import io.calimero.SerialNumber;
import io.calimero.knxnetip.KNXnetIPTunnel.TunnelingLayer;
import io.calimero.knxnetip.servicetype.ConnectResponse;
import io.calimero.knxnetip.servicetype.DisconnectResponse;
import io.calimero.knxnetip.servicetype.KNXnetIPHeader;
import io.calimero.knxnetip.servicetype.PacketHelper;
import io.calimero.knxnetip.util.HPAI;
import io.calimero.knxnetip.util.TunnelCRD;
import io.calimero.link.medium.KNXMediumSettings;

/**
 * A session status sent by the server after authentication ends the secure session and its tunnels, and a session
 * that was closed can be set up again on the same connection. The server here is a stand-in that does the session
 * setup and the tunnel connect, no device authentication.
 */
class SecureSessionStatusTest {
	private static final int SecureWrapper = 0x0950;
	private static final int SecureSessionResponse = 0x0952;
	private static final int SecureSessionStatus = 0x0954;
	private static final int sessionId = 1;
	private static final int secondSessionId = 2;

	private ServerSocket serverSocket;
	private TcpConnection conn;
	private final CountDownLatch sendStatus = new CountDownLatch(1);
	private final CountDownLatch closeSeen = new CountDownLatch(1);
	private volatile int status;

	@BeforeEach
	void init() throws IOException {
		serverSocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
		conn = TcpConnection.newTcpConnection(
				new InetSocketAddress(InetAddress.getLoopbackAddress(), serverSocket.getLocalPort()));
	}

	@AfterEach
	void cleanup() throws IOException {
		if (conn != null)
			conn.close();
		serverSocket.close();
	}

	@ParameterizedTest
	@CsvSource({ "5, server closed secure session", "3, secure session timeout", "2, secure session unauthorized" })
	void statusFromServerClosesSessionAndTunnel(final int statusFromServer, final String reason) throws Exception {
		status = statusFromServer;
		final var afterStatus = CompletableFuture.supplyAsync(this::serve);

		final var closed = new CompletableFuture<CloseEvent>();
		final byte[] userKey = SecureConnection.hashUserPassword("user".toCharArray());
		final var session = conn.newSecureSession(1, userKey, new byte[16]);
		try (var tunnel = SecureConnection.newTunneling(TunnelingLayer.LinkLayer, session,
				KNXMediumSettings.BackboneRouter)) {
			tunnel.addConnectionListener(new KNXListener() {
				@Override
				public void frameReceived(final FrameEvent e) {}

				@Override
				public void connectionClosed(final CloseEvent e) {
					closed.complete(e);
				}
			});
			sendStatus.countDown();

			final var event = closed.get(5, TimeUnit.SECONDS);
			assertEquals(CloseEvent.SERVER_REQUEST, event.getInitiator());
			assertEquals(reason, event.getReason());
			assertEquals(KNXnetIPConnection.CLOSED, tunnel.getState());
			// the stream is still up, so it was the status that ended the session
			assertTrue(conn.isConnected());
			closeSeen.countDown();
		}
		// neither a disconnect request nor a session status goes into the ended session
		assertEquals(List.of(), afterStatus.get(5, TimeUnit.SECONDS));
		assertTrue(session.securedConnections.isEmpty());
		assertFalse(conn.sessions.containsKey(sessionId));
	}

	@Test
	void closedSessionSetsUpAgain() throws Exception {
		final var served = CompletableFuture.runAsync(this::serveTwoSessions);

		final byte[] userKey = SecureConnection.hashUserPassword("user".toCharArray());
		final var session = conn.newSecureSession(1, userKey, new byte[16]);
		SecureConnection.newTunneling(TunnelingLayer.LinkLayer, session, KNXMediumSettings.BackboneRouter).close();
		session.close();

		final KNXnetIPTunnel again;
		try {
			again = SecureConnection.newTunneling(TunnelingLayer.LinkLayer, session, KNXMediumSettings.BackboneRouter);
		}
		catch (final KNXTimeoutException e) {
			// the server's own complaint says more than the timeout
			if (served.isCompletedExceptionally())
				served.join();
			throw e;
		}
		try (again) {
			assertEquals(KNXnetIPConnection.OK, again.getState());
			assertEquals(secondSessionId, session.id());
			assertTrue(conn.isConnected());
		}
		served.get(5, TimeUnit.SECONDS);
	}

	// returns the service types the client sent in the session after the server's status
	private List<Integer> serve() {
		try (Socket s = serverSocket.accept()) {
			final InputStream in = s.getInputStream();
			final OutputStream out = s.getOutputStream();

			final Key key = serveSessionSetup(in, out, sessionId);
			long seq = 1;
			readFrame(in); // connect request
			out.write(wrap(sessionId, connectResponse(7), seq++, key));

			sendStatus.await(5, TimeUnit.SECONDS);
			out.write(wrap(sessionId, statusPacket(status), seq, key));

			// hanging up before the client has acted on the status would end the session as well
			closeSeen.await(5, TimeUnit.SECONDS);
			final List<Integer> sent = new ArrayList<>();
			s.setSoTimeout(500);
			try {
				while (true) {
					final byte[] frame = readFrame(in);
					final var h = new KNXnetIPHeader(frame, 0);
					if (h.getServiceType() == SecureWrapper) {
						final byte[] plain = (byte[]) SecureConnection.unwrap(h, frame, h.getStructLength(), key)[4];
						sent.add(new KNXnetIPHeader(plain, 0).getServiceType());
					}
				}
			}
			catch (final IOException end) {
				return sent;
			}
		}
		catch (final Exception e) {
			throw new IllegalStateException(e);
		}
	}

	// the second session runs on the same socket as the first one, with its own id, key and sequences
	private void serveTwoSessions() {
		try (Socket s = serverSocket.accept()) {
			final InputStream in = s.getInputStream();
			final OutputStream out = s.getOutputStream();

			serveTunnel(in, out, sessionId, 7, serveSessionSetup(in, out, sessionId));
			readFrame(in); // session status close
			serveTunnel(in, out, secondSessionId, 8, serveSessionSetup(in, out, secondSessionId));
		}
		catch (final Exception e) {
			throw new IllegalStateException(e);
		}
	}

	// connect and disconnect of one tunnel, after the session status with sequence 0
	private static void serveTunnel(final InputStream in, final OutputStream out, final int id, final int channelId,
			final Key key) throws IOException {
		readFrame(in); // connect request
		out.write(wrap(id, connectResponse(channelId), 1, key));
		readFrame(in); // disconnect request
		out.write(wrap(id, PacketHelper.toPacket(new DisconnectResponse(channelId, 0)), 2, key));
	}

	// returns the session key; the session status confirming the authentication is sent with sequence 0
	private static Key serveSessionSetup(final InputStream in, final OutputStream out, final int id)
			throws Exception {
		final byte[] request = readFrame(in);
		final byte[] clientPublicKey = Arrays.copyOfRange(request, 6 + 8, 6 + 8 + 32);
		final KeyPair keyPair = SecureConnection.generateKeyPair();
		final byte[] serverPublicKey = littleEndian(((XECPublicKey) keyPair.getPublic()).getU());
		final Key key = SecureConnection.createSecretKey(
				SecureConnection.sessionKey(SecureConnection.keyAgreement(keyPair.getPrivate(), clientPublicKey)));

		final var response = ByteBuffer.allocate(0x38);
		response.put(new KNXnetIPHeader(SecureSessionResponse, 2 + 32 + 16).toByteArray());
		response.putShort((short) id);
		response.put(serverPublicKey);
		out.write(response.array());

		final byte[] auth = readFrame(in);
		final var h = new KNXnetIPHeader(auth, 0);
		final long seq = (long) SecureConnection.unwrap(h, auth, h.getStructLength(), key)[1];
		assertEquals(0, seq, "sequence of the client's first frame in session " + id);
		out.write(wrap(id, statusPacket(0), 0, key));
		return key;
	}

	private static byte[] connectResponse(final int channelId) {
		return PacketHelper.toPacket(
				new ConnectResponse(channelId, 0, HPAI.Tcp, new TunnelCRD(new IndividualAddress(1, 1, 5))));
	}

	private static byte[] statusPacket(final int status) {
		final var packet = ByteBuffer.allocate(8);
		packet.put(new KNXnetIPHeader(SecureSessionStatus, 2).toByteArray());
		packet.put((byte) status);
		return packet.array();
	}

	private static byte[] wrap(final int id, final byte[] packet, final long seq, final Key key) {
		return SecureConnection.newSecurePacket(id, seq, SerialNumber.of(0), 0, packet, key);
	}

	private static byte[] littleEndian(final BigInteger u) {
		final byte[] be = u.toByteArray();
		final byte[] le = new byte[32];
		for (int i = 0; i < Math.min(32, be.length); i++)
			le[i] = be[be.length - 1 - i];
		return le;
	}

	private static byte[] readFrame(final InputStream in) throws IOException {
		final byte[] header = in.readNBytes(6);
		if (header.length < 6)
			throw new IOException("end of stream");
		final int total = ((header[4] & 0xff) << 8) | (header[5] & 0xff);
		final byte[] frame = Arrays.copyOf(header, total);
		if (in.readNBytes(frame, 6, total - 6) != total - 6)
			throw new IOException("end of stream");
		return frame;
	}
}
