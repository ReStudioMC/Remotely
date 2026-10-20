package redxax.oxy.remotely.host;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.file.Path;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public final class DesktopAgentRelayMain {
    private DesktopAgentRelayMain() { }

    public static void main(String[] args) throws IOException {
        if (args.length != 2 || !Path.of(args[0]).isAbsolute()) throw new IllegalArgumentException("Private Relay Socket And Owner Are Required");
        ProcessHandle owner = ProcessHandle.of(Long.parseLong(args[1])).orElseThrow(() -> new IllegalStateException("Relay Owner Exited"));
        ProcessHandle parent = ProcessHandle.current().parent().orElseThrow(() -> new IllegalStateException("Relay Parent Exited"));
        Path socket = Path.of(args[0]);
        Object identity = DesktopAgentSocketSecurity.verify(socket);
        try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.connect(UnixDomainSocketAddress.of(socket));
            if (!identity.equals(DesktopAgentSocketSecurity.verify(socket))) throw new IOException("Private Relay Socket Identity Changed");
            channel.configureBlocking(false);
            AtomicLong writeDeadline = new AtomicLong();
            Thread.ofPlatform().daemon(true).name("ACP Relay Watchdog").start(() -> {
                try {
                    while (true) {
                        long deadline = writeDeadline.get();
                        if (!owner.isAlive() || !parent.isAlive() || !channel.isOpen()
                                || deadline != 0 && System.nanoTime() - deadline >= 0) Runtime.getRuntime().halt(0);
                        Thread.sleep(100);
                    }
                } catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
            });
            ArrayBlockingQueue<String> writes = new ArrayBlockingQueue<>(16);
            Thread writer = Thread.startVirtualThread(() -> {
                try {
                    while (channel.isOpen()) {
                        String line = writes.poll(1, TimeUnit.SECONDS);
                        if (line == null) continue;
                        writeDeadline.set(System.nanoTime() + TimeUnit.SECONDS.toNanos(30));
                        System.out.write(line.getBytes(StandardCharsets.UTF_8));
                        System.out.write('\n');
                        System.out.flush();
                        if (System.out.checkError()) break;
                        writeDeadline.set(0);
                    }
                } catch (IOException | InterruptedException ignored) {
                } finally { DesktopAgentRelay.closeChannel(channel); }
            });
            Thread sender = Thread.startVirtualThread(() -> {
                try {
                    BufferedInputStream input = new BufferedInputStream(System.in);
                    String line;
                    while ((line = DesktopAgentRelay.readLine(input)) != null) DesktopAgentRelay.writeFrame(channel, line);
                } catch (IOException ignored) {
                } finally { DesktopAgentRelay.closeChannel(channel); }
            });
            try (DesktopAgentRelay.FrameReader reader = new DesktopAgentRelay.FrameReader(channel)) {
                String line;
                while ((line = reader.next()) != null) {
                    if (!writes.offer(line)) throw new IOException("Relay Output Queue Is Full");
                }
            } finally {
                DesktopAgentRelay.closeChannel(channel);
                sender.interrupt();
                writer.interrupt();
            }
        }
    }
}
