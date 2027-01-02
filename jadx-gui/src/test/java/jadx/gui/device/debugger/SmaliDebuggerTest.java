package jadx.gui.device.debugger;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(30)
class SmaliDebuggerTest {
	private static final Logger LOG = LoggerFactory.getLogger(SmaliDebuggerTest.class);

	private static final long THREAD_ID = 42;

	private FakeApp app;

	@BeforeEach
	void startApp() throws IOException {
		app = new FakeApp();
	}

	@AfterEach
	void stopApp() throws IOException {
		app.close();
	}

	@Test
	void testUnknownMessageOnAttach() throws Exception {
		app.sendAfterHandshake = ddmMessage(0x80000001, "STAG");
		SmaliDebugger debugger = app.attach();
		assertThat(debugger.getAllThreadsSync()).containsExactly(THREAD_ID);
	}

	@Test
	void testCloseConnectionOnFailedAttach() throws Exception {
		app.sendAfterHandshake = packet(1, 0x80, 0, 13, body -> { // error reply
		});
		assertThatThrownBy(app::attach).isInstanceOf(SmaliDebuggerException.class);
		app.thread.join(5000);
		assertThat(app.thread.isAlive()).isFalse();
	}

	@Test
	void testUnknownMessagesAfterAttach() throws Exception {
		SmaliDebugger debugger = app.attach();
		app.sendBeforeThreads = id -> ddmMessage(0x80000001, "STAG");
		assertThat(debugger.getAllThreadsSync()).containsExactly(THREAD_ID);
		app.sendBeforeThreads = id -> ddmMessage(0, "ARTT");
		assertThat(debugger.getAllThreadsSync()).containsExactly(THREAD_ID);
		app.sendBeforeThreads = id -> ddmMessage(id, "ARTT");
		assertThat(debugger.getAllThreadsSync()).containsExactly(THREAD_ID);
	}

	@Test
	void testEventWithSameIdAsRequest() throws Exception {
		SmaliDebugger debugger = app.attach();
		List<String> prepared = new ArrayList<>();
		debugger.setClassListener(new SmaliDebugger.ClassListener() {
			@Override
			public void onPrepared(String cls, long id) {
				prepared.add(cls);
			}

			@Override
			public void onUnloaded(String cls) {
				// ignore
			}
		});
		app.sendBeforeThreads = id -> classPrepareEvent(id, app.eventRequests.get(FakeApp.CLASS_PREPARE), "Lapp/Main;");
		assertThat(debugger.getAllThreadsSync()).containsExactly(THREAD_ID);
		assertThat(prepared).containsExactly("app.Main");
	}

	private static byte[] ddmMessage(int id, String type) throws IOException {
		return packet(id, 0, 199, 1, body -> {
			body.write(type.getBytes(US_ASCII));
			body.writeInt(0);
		});
	}

	private static byte[] classPrepareEvent(int id, int requestId, String clsSig) throws IOException {
		return packet(id, 0, 64, 100, body -> {
			body.writeByte(0); // suspend policy: none
			body.writeInt(1);
			body.writeByte(FakeApp.CLASS_PREPARE);
			body.writeInt(requestId);
			body.writeLong(THREAD_ID);
			body.writeByte(1); // type tag: class
			body.writeLong(7);
			body.writeInt(clsSig.length());
			body.write(clsSig.getBytes(US_ASCII));
			body.writeInt(7);
		});
	}

	private static byte[] packet(int id, int flags, int cmdSet, int cmd, BodyWriter writer) throws IOException {
		ByteArrayOutputStream body = new ByteArrayOutputStream();
		writer.write(new DataOutputStream(body));
		ByteArrayOutputStream packet = new ByteArrayOutputStream();
		DataOutputStream out = new DataOutputStream(packet);
		out.writeInt(11 + body.size());
		out.writeInt(id);
		out.writeByte(flags);
		out.writeByte(cmdSet);
		out.writeByte(cmd);
		body.writeTo(out);
		return packet.toByteArray();
	}

	private interface BodyWriter {
		void write(DataOutputStream body) throws IOException;
	}

	private interface MessageBuilder {
		byte[] build(int requestPacketId) throws IOException;
	}

	/**
	 * App side of the debugger connection
	 */
	private static class FakeApp {
		private static final int CLASS_PREPARE = 8;

		private final ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
		private final Map<Integer, Integer> eventRequests = new ConcurrentHashMap<>();
		private final Thread thread = new Thread(this::run, "fake-app");
		private volatile Socket socket;
		private volatile byte[] sendAfterHandshake = new byte[0];
		private volatile MessageBuilder sendBeforeThreads = id -> new byte[0];

		private FakeApp() throws IOException {
			thread.setDaemon(true);
			thread.start();
		}

		private SmaliDebugger attach() throws SmaliDebuggerException {
			return SmaliDebugger.attach(server.getInetAddress().getHostAddress(), server.getLocalPort(), info -> {
			});
		}

		private void run() {
			try {
				socket = server.accept();
				DataInputStream in = new DataInputStream(socket.getInputStream());
				DataOutputStream out = new DataOutputStream(socket.getOutputStream());
				out.write(in.readNBytes(14)); // handshake
				out.write(sendAfterHandshake);
				while (true) {
					int bodyLen = in.readInt() - 11;
					int id = in.readInt();
					in.readByte(); // flags
					int cmd = in.readUnsignedShort();
					byte[] body = in.readNBytes(bodyLen);
					if (cmd == (1 << 8 | 4)) { // all threads
						out.write(sendBeforeThreads.build(id));
					}
					out.write(reply(id, cmd, body));
				}
			} catch (IOException e) {
				LOG.debug("Connection closed: {}", e.toString());
			}
		}

		private byte[] reply(int id, int cmd, byte[] request) throws IOException {
			return packet(id, 0x80, 0, 0, body -> {
				switch (cmd) {
					case 1 << 8 | 7: // id sizes
						for (int i = 0; i < 5; i++) {
							body.writeInt(8);
						}
						break;
					case 1 << 8 | 4: // all threads
						body.writeInt(1);
						body.writeLong(THREAD_ID);
						break;
					case 15 << 8 | 1: // event request
						eventRequests.put((int) request[0], id);
						body.writeInt(id);
						break;
					default:
						break;
				}
			});
		}

		private void close() throws IOException {
			server.close();
			if (socket != null) {
				socket.close();
			}
		}
	}
}
