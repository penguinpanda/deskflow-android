import java.io.*;
import java.net.*;
import java.nio.*;
import java.util.*;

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

    static FileOutputStream out;

    static int buttons = 0;
    static int lastX = -1;
    static int lastY = -1;
    static int virtualX = -1;
    static int virtualY = -1;

    /** Movement loop period and the physical distance it may cover per tick (~3000 units/s). */
    static final long TICK_MS = 8;
    static final int MAX_STEP_PER_TICK = 24;

    /** Acceleration curve reported by dumpsys input for this device. */
    static final double ACCEL_SCALE = 1.0;
    static final double ACCEL_LOW = 500.0;
    static final double ACCEL_HIGH = 3000.0;
    static final double ACCEL_FACTOR = 3.0;

    /** Latest absolute target reported by the client, used to catch up once movement stops. */
    static volatile int targetX = -1;
    static volatile int targetY = -1;
    static volatile long lastMoveAt = 0;

    /** Logical screen size, used to recognise "pointer pushed against an edge". */
    static int screenW = 0;
    static int screenH = 0;
    static int mods = 0;
    static final LinkedHashSet<Integer> pressed = new LinkedHashSet<>();

    public static void main(String[] args) throws Exception {
        log("starting bridge");
        out = createDevice("Deskflow Virtual Input", descriptor());
        log("composite device created");
        readScreenSize();
        Thread.sleep(1500);

        ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT));
        log("listening on 127.0.0.1:" + PORT);

        // The input stack amplifies movement depending on how fast it arrives (scale 1..3 between
        // 500 and 3000 units/s), so replaying Deskflow's absolute position one delta at a time
        // never lands where intended. Instead drive the pointer from a fixed-rate loop and invert
        // that acceleration curve: each tick asks for a small physical step and computes the
        // report delta that produces it. The cursor then tracks the target 1:1.
        Thread mover = new Thread(new Runnable() {
            @Override
            public void run() {
                while (true) {
                    try {
                        Thread.sleep(TICK_MS);
                        if (targetX < 0 || virtualX < 0) continue;
                        int gapX = targetX - virtualX;
                        int gapY = targetY - virtualY;
                        if (gapX == 0 && gapY == 0) continue;
                        int stepX = clampInt(gapX, -MAX_STEP_PER_TICK, MAX_STEP_PER_TICK);
                        int stepY = clampInt(gapY, -MAX_STEP_PER_TICK, MAX_STEP_PER_TICK);
                        int reportX = inverseAcceleration(stepX);
                        int reportY = inverseAcceleration(stepY);
                        synchronized (UhidBridge.class) {
                            sendMouse(reportX, reportY, 0);
                            virtualX += stepX;
                            virtualY += stepY;
                        }
                    } catch (InterruptedException ignored) {
                        return;
                    } catch (IOException e) {
                        // device may be gone while the tablet reboots
                    }
                }
            }
        });
        mover.setDaemon(true);
        mover.start();
        while (true) {
            final Socket socket = server.accept();
            log("client connected: " + socket.getRemoteSocketAddress());
            Thread worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        handle(socket);
                    } catch (Exception e) {
                        log("client error: " + e);
                    } finally {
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

    static void dispatch(String line) throws IOException {
        String[] parts = line.split("\\s+");
        switch (parts[0]) {
            case "M": {
                int x = Integer.parseInt(parts[1]);
                int y = Integer.parseInt(parts[2]);
                targetX = x;
                targetY = y;
                lastMoveAt = System.currentTimeMillis();
                // Touching an edge is the only moment where the real cursor position is known for
                // certain: it is clamped at 0 or at the last pixel. Overshoot into the edge and
                // adopt that position, which wipes out any drift accumulated while moving.
                if (screenW > 0 && screenH > 0) {
                    if (x <= 0) { pinAxis(-1, true); virtualX = 0; }
                    else if (x >= screenW - 1) { pinAxis(1, true); virtualX = screenW - 1; }
                    if (y <= 0) { pinAxis(-1, false); virtualY = 0; }
                    else if (y >= screenH - 1) { pinAxis(1, false); virtualY = screenH - 1; }
                }
                if (virtualX < 0) {
                    virtualX = x;
                    virtualY = y;
                }
                // The mover thread walks towards targetX/targetY at its own pace.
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
                pressed.remove(usage);
                pressed.add(usage);
                while (pressed.size() > 6) {
                    Iterator<Integer> it = pressed.iterator();
                    it.next();
                    it.remove();
                }
                sendKeyboard();
                break;
            }
            case "KU": {
                int usage = Integer.parseInt(parts[1]) & 0xFF;
                pressed.remove(usage);
                sendKeyboard();
                break;
            }
            default:
                log("unknown command: " + line);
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
    /** Drive the cursor hard into one edge so the system clamps it there. */
    static void pinAxis(int dir, boolean horizontal) throws IOException {
        int current = horizontal ? virtualX : virtualY;
        int edge = dir < 0 ? 0 : (horizontal ? screenW - 1 : screenH - 1);
        if (Math.abs(current - edge) <= 2) return; // already known to be there
        for (int i = 0; i < 26; i++) {
            if (horizontal) sendMouse(dir * 127, 0, 0);
            else sendMouse(0, dir * 127, 0);
        }
    }

    /** Current logical screen size, honouring the rotation (wm size always reports portrait). */
    static void readScreenSize() {
        try {
            Process process = Runtime.getRuntime().exec(new String[]{
                    "sh", "-c", "dumpsys window displays | grep -m1 'cur='"});
            BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
            String line;
            java.util.regex.Pattern current = java.util.regex.Pattern.compile("cur=(\\d+)x(\\d+)");
            java.util.regex.Pattern any = java.util.regex.Pattern.compile("(\\d+)x(\\d+)");
            while ((line = reader.readLine()) != null) {
                java.util.regex.Matcher m = current.matcher(line);
                if (!m.find()) m = any.matcher(line);
                if (m.find(0) || m.hitEnd()) {
                    screenW = Integer.parseInt(m.group(1));
                    screenH = Integer.parseInt(m.group(2));
                    break;
                }
            }
            reader.close();
            if (screenW <= 0 || screenH <= 0) {
                screenW = 2560;
                screenH = 1600;
            }
            log("screen size " + screenW + "x" + screenH);
        } catch (Exception e) {
            screenW = 2560;
            screenH = 1600;
            log("screen size probe failed, assuming " + screenW + "x" + screenH + ": " + e);
        }
    }

    static int clampInt(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    /** How much the input stack multiplies a movement that arrives at the given speed. */
    static double accelerationFor(double unitsPerSecond) {
        if (unitsPerSecond <= ACCEL_LOW) return ACCEL_SCALE;
        if (unitsPerSecond >= ACCEL_HIGH) return ACCEL_SCALE * ACCEL_FACTOR;
        double alpha = (unitsPerSecond - ACCEL_LOW) / (ACCEL_HIGH - ACCEL_LOW);
        return ACCEL_SCALE * (1 + alpha * (ACCEL_FACTOR - 1));
    }

    /** Report delta that makes the system move "physical" units after its own acceleration. */
    static int inverseAcceleration(int physical) {
        double seconds = TICK_MS / 1000.0;
        double delta = physical;
        for (int i = 0; i < 12; i++) {
            double factor = accelerationFor(delta / seconds);
            if (factor <= 0) break;
            delta = physical / factor;
        }
        return clampInt((int) Math.round(delta), -127, 127);
    }

    static void sendMouseMoveSmooth(int dx, int dy) throws IOException {
        // 8 units per report with a gap between reports keeps the reported velocity under the
        // input stack's acceleration curve. Bursting several reports back to back looks like one
        // huge jump to InputReader and gets amplified, which is what made the cursor overshoot.
        final int step = 8;
        int remainingX = dx;
        int remainingY = dy;
        int guard = 0;
        while ((remainingX != 0 || remainingY != 0) && guard++ < 400) {
            int sx = Math.max(-step, Math.min(step, remainingX));
            int sy = Math.max(-step, Math.min(step, remainingY));
            sendMouse(sx, sy, 0);
            remainingX -= sx;
            remainingY -= sy;
            if (remainingX != 0 || remainingY != 0) {
                try {
                    Thread.sleep(3);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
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
