import java.io.*;
import java.net.*;
import java.nio.*;
import java.util.*;

/**
 * Probe: does HarmonyOS render a cursor for a virtual stylus (digitizer) that reports
 * absolute coordinates with hover (InRange without TipSwitch)?
 *
 * Protocol on 127.0.0.1:24802, one command per line:
 *   H <x> <y>   hover  (InRange=1, TipSwitch=0)   x,y in 0..32767
 *   T <x> <y>   touch  (InRange=1, TipSwitch=1)
 *   U           lift   (InRange=0, TipSwitch=0)
 */
public class StylusProbe {

    static final int UHID_CREATE2 = 11;
    static final int UHID_INPUT2 = 12;
    static final int PORT = 24802;

    static FileOutputStream out;

    public static void main(String[] args) throws Exception {
        log("probe starting");
        out = createDevice("Deskflow Virtual Stylus", descriptor());
        log("device created");
        Thread.sleep(1500);

        ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT));
        log("listening on 127.0.0.1:" + PORT);
        while (true) {
            Socket socket = server.accept();
            try {
                handle(socket);
            } catch (Exception e) {
                log("client error: " + e);
            } finally {
                try { socket.close(); } catch (IOException ignored) {}
            }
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
            String[] parts = line.split("\\s+");
            int x = 16384;
            int y = 16384;
            boolean tip = false;
            boolean inRange = false;
            if (parts[0].equals("H") || parts[0].equals("T")) {
                x = Integer.parseInt(parts[1]);
                y = Integer.parseInt(parts[2]);
                inRange = true;
                tip = parts[0].equals("T");
            } else if (parts[0].equals("U")) {
                inRange = false;
                tip = false;
            } else {
                continue;
            }
            send(x, y, tip, inRange, tip ? 200 : 0);
            log("sent " + parts[0] + " " + x + "," + y);
        }
    }

    static void send(int x, int y, boolean tip, boolean inRange, int pressure) throws IOException {
        // report id 1: tip(1) | inRange(1) | pad(6) | x(2) | y(2)
        byte[] report = new byte[7];
        report[0] = 0x01;
        int flags = 0;
        if (tip) flags |= 0x01;
        if (inRange) flags |= 0x02;
        report[1] = (byte) flags;
        report[2] = (byte) (x & 0xFF);
        report[3] = (byte) ((x >> 8) & 0xFF);
        report[4] = (byte) (y & 0xFF);
        report[5] = (byte) ((y >> 8) & 0xFF);
        report[6] = (byte) pressure;
        writeInput(report);
    }

    static synchronized void writeInput(byte[] data) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(4 + 2 + data.length).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(UHID_INPUT2);
        buffer.putShort((short) data.length);
        buffer.put(data);
        out.write(buffer.array());
        out.flush();
    }

    static FileOutputStream createDevice(String name, byte[] descriptor) throws IOException {
        RandomAccessFile raf = new RandomAccessFile("/dev/uhid", "rw");
        java.io.FileDescriptor fd = raf.getFD();
        FileOutputStream stream = new FileOutputStream(fd);
        final FileInputStream events = new FileInputStream(fd);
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
        header.putShort((short) 0x03);   // BUS_USB
        header.putInt(0x1d6b);           // vendor
        header.putInt(0x0104);           // product
        header.putInt(0x0100);           // version
        header.putInt(0);                // country
        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        packet.write(header.array());
        packet.write(descriptor);
        stream.write(packet.toByteArray());
        stream.flush();
        return stream;
    }

    static byte[] descriptor() {
        byte[] d = new byte[] {
            0x05, 0x0D,                          // Usage Page (Digitizers)
            0x09, 0x02,                          // Usage (Pen)
            (byte) 0xA1, 0x01,                   // Collection (Application)
            (byte) 0x85, 0x01,                   //   Report ID (1)
            0x09, 0x20,                          //   Usage (Stylus)
            (byte) 0xA1, 0x00,                   //   Collection (Physical)
            0x09, 0x42,                          //     Usage (Tip Switch)
            0x09, 0x32,                          //     Usage (In Range)
            0x15, 0x00, 0x25, 0x01,              //     Logical 0..1
            0x75, 0x01, (byte) 0x95, 0x02,       //     Size 1, Count 2
            (byte) 0x81, 0x02,                   //     Input (Data,Var,Abs)
            0x75, 0x06, (byte) 0x95, 0x01,       //     padding
            (byte) 0x81, 0x01,                   //     Input (Const)
            0x05, 0x01, 0x09, 0x30, 0x09, 0x31,  //     X, Y
            0x16, 0x00, 0x00, 0x26, (byte) 0xFF, 0x7F,
            0x75, 0x10, (byte) 0x95, 0x02,       //     Size 16, Count 2
            (byte) 0x81, 0x02,                   //     Input (Data,Var,Abs)
            0x05, 0x0D, 0x09, 0x30,              //     Tip Pressure
            0x15, 0x00, 0x25, (byte) 0xFF,
            0x75, 0x08, (byte) 0x95, 0x01,
            (byte) 0x81, 0x02,
            (byte) 0xC0, (byte) 0xC0
        };
        return d;
    }

    static void log(String message) {
        System.out.println("[stylus-probe] " + message);
    }
}