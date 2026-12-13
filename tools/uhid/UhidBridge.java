import java.io.*;
import java.net.*;
import java.nio.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * UHID bridge: one composite HID device (mouse + keyboard) created on /dev/uhid,
 * driven by a tiny line protocol on 127.0.0.1:24801. Runs as the shell user via
 * app_process (shell is in the "uhid" group on the DBY-W09 tablet).
 *
 * Commands (one per line):
 *   M <x> <y>         absolute pointer position (converted to relative deltas)
 *   B <button> <1|0>  button 1=left 2=right 3=middle
 *   W <delta>         wheel, multiples of 120 (+ = up)
 *   KM <mods>         HID modifier byte
 *   KD <usage>        key down (USB HID usage id)
 *   KU <usage>        key up
 */
public class UhidBridge {

    static final int UHID_CREATE2 = 11;
    static final int UHID_INPUT2 = 12;
    static final int PORT = 24801;
    static final AtomicBoolean clientActive = new AtomicBoolean(false);

    static FileOutputStream out;

    static int buttons = 0;
    static int lastX = -1;
    static int lastY = -1;
    static int virtualX = -1;
    static int virtualY = -1;

    /** 0..1: how much of the remaining distance one event is allowed to cover. */
    static final double DAMPING = 0.55;

    /** Latest absolute target reported by the client, used to catch up once movement stops. */
    static volatile int targetX = -1;
    static volatile int targetY = -1;
    static volatile long lastMoveAt = 0;
    static int mods = 0;
    static final LinkedHashSet<Integer> pressed = new LinkedHashSet<>();

    public static void main(String[] args) throws Exception {
        log("starting bridge");
        out = createDevice("Deskflow Virtual Input", descriptor());
        log("composite device created");
        Thread.sleep(1500);

        ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT));
        log("listening on 127.0.0.1:" + PORT);

        // Damped movement keeps the cursor calm while the hand moves, but it can stop short of the
        // last reported position. Once the client stops sending (pointer at rest), walk the
        // remaining distance so the cursor always ends exactly where Deskflow asked it to be.
        Thread catchUp = new Thread(new Runnable() {
            @Override
            public void run() {
                while (true) {
                    try {
                        Thread.sleep(12);
                        if (targetX < 0 || virtualX < 0) continue;
                        if (System.currentTimeMillis() - lastMoveAt < 30) continue;
                        int gapX = targetX - virtualX;
                        int gapY = targetY - virtualY;
                        if (gapX == 0 && gapY == 0) continue;
                        try {
                            synchronized (UhidBridge.class) {
                                sendMouseMoveSmooth(gapX, gapY);
                                virtualX = targetX;
                                virtualY = targetY;
                            }
                        } catch (IOException e) {
                            log("catch-up failed: " + e);
                        }
                    } catch (InterruptedException ignored) {
                        return;
                    }
                }
            }
        });
        catchUp.setDaemon(true);
        catchUp.start();
        while (true) {
            final Socket socket = server.accept();
            if (!clientActive.compareAndSet(false, true)) {
                socket.close();
                log("rejected extra client; one input owner is allowed");
                continue;
            }
            log("client connected: " + socket.getRemoteSocketAddress());
            Thread worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        handle(socket);
                    } catch (Exception e) {
                        log("client error: " + e);
                    } finally {
                        releaseAllInputs();
                        clientActive.set(false);
                        try { socket.close(); } catch (IOException ignored) {}
                        log("client disconnected");
                    }
                }
            });
            worker.setDaemon(true);
            worker.start();
        }
    }

    static void handle(Socket socket) throws IOException {
        BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), "UTF-8"));
        PrintWriter outw = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), "UTF-8"), true);
        outw.println("READY");
        String line;
        while ((line = in.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty()) continue;
            try {
                dispatch(line);
            } catch (Exception e) {
                log("command failed: " + line + " -> " + e);
            }
        }
    }

    static synchronized void dispatch(String line) throws IOException {
        String[] parts = line.split("\\s+");
        switch (parts[0]) {
            case "M": {
                int x = Integer.parseInt(parts[1]);
                int y = Integer.parseInt(parts[2]);
                targetX = x;
                targetY = y;
                lastMoveAt = System.currentTimeMillis();
                if (virtualX < 0) {
                    virtualX = x;
                    virtualY = y;
                    return;
                }
                // Damped approach: move only part of the remaining gap per event. The cursor still
                // converges on the target (Deskflow keeps sending absolute positions), but each
                // step is smaller, so Android's pointer acceleration barely kicks in.
                int gapX;
                int gapY;
                int stepX;
                int stepY;
                synchronized (UhidBridge.class) {
                    gapX = x - virtualX;
                    gapY = y - virtualY;
                    if (gapX == 0 && gapY == 0) return;
                    stepX = (int) Math.round(gapX * DAMPING);
                    stepY = (int) Math.round(gapY * DAMPING);
                    if (stepX == 0) stepX = gapX > 0 ? 1 : -1;
                    if (stepY == 0) stepY = gapY > 0 ? 1 : -1;
                    virtualX += stepX;
                    virtualY += stepY;
                }
                sendMouseMoveSmooth(stepX, stepY);
                break;
            }
            case "B": {
                int button = Integer.parseInt(parts[1]);
                boolean down = "1".equals(parts[2]);
                int bit = button == 1 ? 1 : button == 2 ? 2 : button == 3 ? 4 : 0;
                if (bit == 0) return;
                if (down) buttons |= bit; else buttons &= ~bit;
                sendMouse(0, 0, 0);
                break;
            }
            case "W": {
                int delta = Integer.parseInt(parts[1]);
                int wheel = delta / 120;
                if (wheel == 0) return;
                sendMouse(0, 0, Math.max(-127, Math.min(127, wheel)));
                break;
            }
            case "KM": {
                mods = Integer.parseInt(parts[1]) & 0xFF;
                sendKeyboard();
                break;
            }
            case "KD": {
                int usage = Integer.parseInt(parts[1]) & 0xFF;
                if (usage == 0 || usage > 0x65) return;
                pressed.remove(usage);
                pressed.add(usage);
                sendKeyboard();
                break;
            }
            case "KU": {
                int usage = Integer.parseInt(parts[1]) & 0xFF;
                if (usage == 0 || usage > 0x65) return;
                pressed.remove(usage);
                sendKeyboard();
                break;
            }
            default:
                log("unknown command: " + line);
        }
    }

    static synchronized void releaseAllInputs() {
        try {
            buttons = 0;
            mods = 0;
            pressed.clear();
            sendMouse(0, 0, 0);
            sendKeyboard();
        } catch (IOException e) {
            log("failed to release inputs: " + e);
        }
    }

    static int clampByte(int value) {
        return Math.max(-127, Math.min(127, value));
    }

    /**
     * Android applies pointer acceleration per input event, so one big REL report makes the cursor
     * fly. Split the movement into small steps: each report is then seen as a slow move and the
     * cursor tracks the finger much more naturally.
     */
    static void sendMouseMoveSmooth(int dx, int dy) throws IOException {
        final int step = 12;
        int remainingX = dx;
        int remainingY = dy;
        int guard = 0;
        while ((remainingX != 0 || remainingY != 0) && guard++ < 200) {
            int sx = Math.max(-step, Math.min(step, remainingX));
            int sy = Math.max(-step, Math.min(step, remainingY));
            sendMouse(sx, sy, 0);
            remainingX -= sx;
            remainingY -= sy;
        }
    }

    static void sendMouse(int dx, int dy, int wheel) throws IOException {
        // report id 1: buttons(1) + x(1) + y(1) + wheel(1)
        byte[] report = new byte[5];
        report[0] = 0x01;
        report[1] = (byte) (buttons & 0x07);
        report[2] = (byte) clampByte(dx);
        report[3] = (byte) clampByte(dy);
        report[4] = (byte) wheel;
        writeInput(report);
    }

    static void sendKeyboard() throws IOException {
        // report id 2: modifiers(1) + reserved(1) + 6 key usages
        byte[] report = new byte[9];
        report[0] = 0x02;
        report[1] = (byte) mods;
        if (pressed.size() > 6) {
            // USB boot keyboard rollover indication: do not silently lose an older held key.
            Arrays.fill(report, 3, 9, (byte) 0x01);
            writeInput(report);
            return;
        }
        int index = 3;
        for (Integer usage : pressed) {
            if (index >= 9) break;
            report[index++] = (byte) (int) usage;
        }
        writeInput(report);
    }

    static synchronized void writeInput(byte[] data) throws IOException {
        // uhid_event = { u32 type; union { ... } }, and uhid_input2_req = { u16 size; u8 data[] }.
        // Forgetting the 4-byte type header makes the kernel read a garbage type and reject the
        // write with ENOTSUP.
        ByteBuffer buffer = ByteBuffer.allocate(4 + 2 + data.length).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(UHID_INPUT2);
        buffer.putShort((short) data.length);
        buffer.put(data);
        out.write(buffer.array());
        out.flush();
    }

    static FileOutputStream createDevice(String name, byte[] descriptor) throws IOException {
        // Open the node read-write and share the SAME file descriptor for reading and writing.
        // Opening /dev/uhid twice would create two independent uhid clients, and never reading the
        // kernel events (UHID_START/OPEN/CLOSE) makes the device go dead after a moment - writes
        // then fail with ENOTSUP. A reader thread drains those events instead.
        RandomAccessFile raf = new RandomAccessFile("/dev/uhid", "rw");
        FileDescriptor descriptorFile = raf.getFD();
        FileOutputStream stream = new FileOutputStream(descriptorFile);
        final FileInputStream events = new FileInputStream(descriptorFile);
        Thread drain = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] buffer = new byte[512];
                log("event reader started");
                try {
                    while (true) {
                        int n = events.read(buffer);
                        if (n < 0) {
                            log("event reader saw EOF");
                            break;
                        }
                        if (n >= 4) {
                            int type = (buffer[0] & 0xFF) | ((buffer[1] & 0xFF) << 8)
                                | ((buffer[2] & 0xFF) << 16) | ((buffer[3] & 0xFF) << 24);
                            log("uhid event type=" + type + " len=" + n);
                        }
                    }
                } catch (Throwable t) {
                    log("event reader stopped: " + t);
                }
            }
        });
        drain.setDaemon(true);
        drain.start();

        ByteBuffer header = ByteBuffer.allocate(4 + 128 + 64 + 64 + 2 + 2 + 16).order(ByteOrder.LITTLE_ENDIAN);
        header.putInt(UHID_CREATE2);
        byte[] nameBytes = name.getBytes("UTF-8");
        System.arraycopy(nameBytes, 0, header.array(), 4, Math.min(127, nameBytes.length));
        header.position(4 + 128 + 64 + 64);
        header.putShort((short) descriptor.length);
        header.putShort((short) 0x03); // BUS_USB
        header.putInt(0x1d6b);
        header.putInt(0x0001);
        header.putInt(1);
        header.putInt(0);

        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        packet.write(header.array());
        packet.write(descriptor);
        stream.write(packet.toByteArray());
        stream.flush();
        return stream;
    }

    /** Report id 1 = mouse, report id 2 = keyboard, both as top level collections. */
    static byte[] descriptor() {
        return new byte[]{
            // ---- mouse ----
            0x05, 0x01, 0x09, 0x02, (byte) 0xA1, 0x01,
            (byte) 0x85, 0x01,
            0x09, 0x01, (byte) 0xA1, 0x00,
            0x05, 0x09, 0x19, 0x01, 0x29, 0x03,
            0x15, 0x00, 0x25, 0x01, 0x75, 0x01, (byte) 0x95, 0x03,
            (byte) 0x81, 0x02,
            0x75, 0x05, (byte) 0x95, 0x01, (byte) 0x81, 0x01,
            0x05, 0x01, 0x09, 0x30, 0x09, 0x31,
            0x15, (byte) 0x81, 0x25, 0x7F, 0x75, 0x08, (byte) 0x95, 0x02,
            (byte) 0x81, 0x06,
            0x09, 0x38, 0x15, (byte) 0x81, 0x25, 0x7F, 0x75, 0x08,
            (byte) 0x95, 0x01, (byte) 0x81, 0x06,
            (byte) 0xC0, (byte) 0xC0,
            // ---- keyboard ----
            0x05, 0x01, 0x09, 0x06, (byte) 0xA1, 0x01,
            (byte) 0x85, 0x02,
            0x05, 0x07, 0x19, (byte) 0xE0, 0x29, (byte) 0xE7,
            0x15, 0x00, 0x25, 0x01, 0x75, 0x01, (byte) 0x95, 0x08,
            (byte) 0x81, 0x02,
            (byte) 0x95, 0x01, 0x75, 0x08, (byte) 0x81, 0x01,
            (byte) 0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65,
            0x05, 0x07, 0x19, 0x00, 0x29, 0x65, (byte) 0x81, 0x00,
            (byte) 0xC0
        };
    }

    static void log(String message) {
        System.out.println("[uhid-bridge] " + message);
        System.out.flush();
    }
}
