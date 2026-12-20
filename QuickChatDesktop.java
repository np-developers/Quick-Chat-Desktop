import javax.swing.*;
import javax.swing.text.JTextComponent;
import java.awt.*;
import java.awt.datatransfer.DataFlavor;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.geom.Ellipse2D;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;

/**
 * QuickChat Desktop (basic): Wi-Fi connection + file sharing with the QuickChat Android app.
 * Works on Windows and Linux (and macOS). Needs Java 11+.
 *
 * Protocol (same as LanBridge.java on the phone):
 *   frame = [type:1][length:4 big endian][payload]
 *   type 1 = JSON, type 2 = file data (8 byte file id + bytes), type 3 = file end (8 byte file id)
 *   Discovery: phone broadcasts "QCLAN1|deviceId|name|tcpPort" on UDP 45898; this PC broadcasts "QCDSK1|id|name|tcpPort";
 *   a phone that taps this PC sends "QCWANT1|id|name|tcpPort" (UDP) and this PC then connects to it.
 *   Connect: TCP 45899, send {"t":"hello",...}, phone user taps Accept -> {"t":"hello_ok"}.
 *   Desktop <-> desktop: both PCs broadcast "QCDSK1" and listen on TCP 45899; the PC that is clicked shows an Accept dialog.
 */
public class QuickChatDesktop {
    static final int TCP_PORT = Integer.getInteger("qc.tcp", 45899), UDP_PORT = 45898;
    static final int F_JSON = 1, F_DATA = 2, F_END = 3;
    static final int MAX_FRAME = 8 * 1024 * 1024;

    // ---------------------------------------------------------------- state
    static String myId, myName;
    static File saveDir;

    static class Device {
        String id, name, ip;
        int port;
        long seen;

        public String toString() {
            return name + "  (" + ip + ")";
        }
    }

    /** one row of the chat list (like the phone's Chats tab) */
    static class ChatRow {
        String id, name, ip, last = "", time = "";
        int port;
        long t;
        boolean online, pinned;
    }

    static class Incoming {
        File tmp;
        OutputStream os;
        String name, uid;
        long size, got, last;
        Bubble bub;
        RxFolder folder;       // set when this file belongs to a folder coming from the phone
        File dest;             // final place of a folder file
        long t0 = System.nanoTime();
        // socket reader -> queue -> disk writer thread (a slow disk / antivirus must never stall the network)
        final BlockingQueue<Chunk> q = new ArrayBlockingQueue<>(96);
        volatile boolean dead;
    }

    static final class Chunk {
        final byte[] b;
        final int off, len;

        Chunk(byte[] b, int off, int len) {
            this.b = b;
            this.off = off;
            this.len = len;
        }
    }

    static final Chunk END_MARK = new Chunk(null, 0, 0), ABORT_MARK = new Chunk(null, 0, 0);

    // UI
    static JFrame frame;
    static DefaultListModel<ChatRow> listModel = new DefaultListModel<>();
    static JList<ChatRow> deviceList;

    // network
    static final Map<String, Device> devices = new ConcurrentHashMap<>();
    static volatile Socket sock;
    static volatile DataOutputStream out;
    static volatile boolean connected;
    static final Map<Long, Incoming> incoming = new ConcurrentHashMap<>();
    static final ExecutorService sender = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "qc-send");
        t.setDaemon(true);
        return t;
    });

    // ---------------------------------------------------------------- main
    public static void main(String[] args) throws Exception {
        Thread hires = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(Long.MAX_VALUE);
                } catch (InterruptedException ignored) {
                }
            }
        }, "qc-hires-timer");
        hires.setDaemon(true);
        hires.start();
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception ignored) {
        }
        loadIdentity();
        themeFile = new File(System.getProperty("user.home"), ".quickchat-desktop" + File.separator + "theme.txt");
        try {
            String tm = themeFile.exists() ? new String(Files.readAllBytes(themeFile.toPath()), StandardCharsets.UTF_8).trim() : "system";
            themeMode = tm.equals("dark") ? 1 : tm.equals("light") ? 2 : 0;
        } catch (Exception ignored) {
        }
        usePalette(themeMode == 1 || (themeMode == 0 && systemDark()));
        saveDir = new File(System.getProperty("user.home"), "Downloads" + File.separator + "QuickChat");
        saveDir.mkdirs();
        try {
            File[] stale = saveDir.listFiles((dir0, n) -> n.startsWith("qcrecv") && n.endsWith(".part"));
            if (stale != null) for (File f : stale) f.delete();
        } catch (Exception ignored) {
        }
        SwingUtilities.invokeAndWait(QuickChatDesktop::buildUi);
        try {
            String[] lp = new String(Files.readAllBytes(LASTPEER.toPath()), StandardCharsets.UTF_8).split("\t", 2);
            peerId = lp[0];
            peerName = lp.length > 1 ? lp[1] : "";
            SwingUtilities.invokeLater(() -> {
                loadHistory(peerId);
                updateHeader(false);
            });
        } catch (Exception ignored) {
        }
        ensureFirewall();                 // Windows: one-time firewall rules, before any socket is opened
        startDiscovery();
        startBeacon();
        startServer();
        THUMBS.execute(Ff::find);
        new javax.swing.Timer(2000, e -> refreshDevices()).start();
        Thread themeWatch = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(4000);
                } catch (InterruptedException e) {
                    return;
                }
                if (themeMode != 0) continue;
                final boolean sd = systemDark();
                if (sd != dark) SwingUtilities.invokeLater(() -> {
                    if (themeMode == 0 && sd != dark) applyDark(sd);
                });
            }
        }, "qc-theme-watch");
        themeWatch.setDaemon(true);
        themeWatch.start();
        Thread pinger = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    return;
                }
                if (connected) {
                    try {
                        sendFrame(F_JSON, "{\"t\":\"ping\"}".getBytes(StandardCharsets.UTF_8));
                    } catch (Exception ignored) {
                    }
                }
            }
        }, "qc-ping");
        pinger.setDaemon(true);
        pinger.start();
    }

    static void loadIdentity() {
        File dir = new File(System.getProperty("user.home"), ".quickchat-desktop");
        dir.mkdirs();
        File f = new File(dir, "id.txt");
        try {
            if (f.exists()) {
                myId = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
            }
        } catch (Exception ignored) {
        }
        if (myId == null || myId.isEmpty()) {
            myId = "pc-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            try {
                Files.write(f.toPath(), myId.getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) {
            }
        }
        try {
            // env first: InetAddress.getLocalHost() does a DNS lookup that can hang for seconds on a LAN without internet
            String hn = System.getenv("COMPUTERNAME");
            if (hn == null || hn.isEmpty()) hn = System.getenv("HOSTNAME");
            if (hn == null || hn.isEmpty()) hn = System.getenv("HOST");
            myName = hn != null && !hn.isEmpty() ? hn : "Desktop";
        } catch (Exception e) {
            myName = "Desktop";
        }
        if (myName == null || myName.isEmpty()) myName = "Desktop";
        try {
            File nf = new File(dir, "name.txt");
            if (nf.exists()) {
                String n = new String(Files.readAllBytes(nf.toPath()), StandardCharsets.UTF_8).trim();
                if (!n.isEmpty()) myName = n;
            }
        } catch (Exception ignored) {
        }
        try {
            File pf = new File(dir, "profile.png");
            if (pf.exists()) myPhoto = javax.imageio.ImageIO.read(pf);
        } catch (Exception ignored) {
        }
    }

    static java.awt.image.BufferedImage myPhoto;
    static AvatarIcon profileAvatar;
    static JLabel profileLabel;

    static File profDir() {
        return new File(System.getProperty("user.home"), ".quickchat-desktop");
    }

    static void saveMyName(String n) {
        n = n.trim();
        if (n.isEmpty()) return;
        myName = n;
        try {
            Files.write(new File(profDir(), "name.txt").toPath(), n.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
        refreshProfileUi();
    }

    /** centre-crop to a square and keep at most 256 px */
    static void saveMyPhoto(File f) {
        try {
            java.awt.image.BufferedImage src = javax.imageio.ImageIO.read(f);
            if (src == null) {
                info("Photo", "Couldn't use that image.");
                return;
            }
            int side = Math.min(src.getWidth(), src.getHeight()), out = Math.min(256, side);
            java.awt.image.BufferedImage dst = new java.awt.image.BufferedImage(out, out, java.awt.image.BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = dst.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.drawImage(src, 0, 0, out, out, (src.getWidth() - side) / 2, (src.getHeight() - side) / 2,
                    (src.getWidth() + side) / 2, (src.getHeight() + side) / 2, null);
            g.dispose();
            javax.imageio.ImageIO.write(dst, "png", new File(profDir(), "profile.png"));
            myPhoto = dst;
        } catch (Exception e) {
            info("Photo", "Couldn't use that image.");
        }
        refreshProfileUi();
    }

    static void removeMyPhoto() {
        myPhoto = null;
        new File(profDir(), "profile.png").delete();
        refreshProfileUi();
    }

    // ---- profile photos over the link (same "photo" message as phone <-> phone, 192 px JPEG, base64)
    static final Map<String, java.awt.image.BufferedImage> peerPhotos = new ConcurrentHashMap<>();

    static File peerPhotoFile(String id) {
        return new File(new File(profDir(), "peers"), id.replaceAll("[^A-Za-z0-9._-]", "_") + ".jpg");
    }

    static java.awt.image.BufferedImage peerPhoto(String id) {
        if (id == null || id.isEmpty()) return null;
        java.awt.image.BufferedImage b = peerPhotos.get(id);
        if (b != null) return b;
        try {
            File f = peerPhotoFile(id);
            if (f.exists()) {
                b = javax.imageio.ImageIO.read(f);
                if (b != null) peerPhotos.put(id, b);
            }
        } catch (Exception ignored) {
        }
        return b;
    }

    static void sendMyPhoto() {
        if (!connected) return;
        try {
            File pf = new File(profDir(), "profile.png");
            String v = String.valueOf(pf.exists() ? pf.lastModified() : System.currentTimeMillis());
            if (myPhoto == null) {
                sendFrame(F_JSON, json("t", "photo", "v", v, "rm", "true").getBytes(StandardCharsets.UTF_8));
                return;
            }
            java.awt.image.BufferedImage sm = new java.awt.image.BufferedImage(192, 192, java.awt.image.BufferedImage.TYPE_INT_RGB);
            Graphics2D g = sm.createGraphics();
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 192, 192);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.drawImage(myPhoto, 0, 0, 192, 192, null);
            g.dispose();
            byte[] out = null;
            for (float q = 0.85f; q >= 0.3f; q -= 0.1f) {
                javax.imageio.ImageWriter w = javax.imageio.ImageIO.getImageWritersByFormatName("jpeg").next();
                javax.imageio.plugins.jpeg.JPEGImageWriteParam pr = new javax.imageio.plugins.jpeg.JPEGImageWriteParam(null);
                pr.setCompressionMode(javax.imageio.ImageWriteParam.MODE_EXPLICIT);
                pr.setCompressionQuality(q);
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                try (javax.imageio.stream.ImageOutputStream ios = javax.imageio.ImageIO.createImageOutputStream(bo)) {
                    w.setOutput(ios);
                    w.write(null, new javax.imageio.IIOImage(sm, null, null), pr);
                }
                w.dispose();
                out = bo.toByteArray();
                if (out.length <= 18000) break;
            }
            sendFrame(F_JSON, json("t", "photo", "v", v, "d", Base64.getEncoder().encodeToString(out)).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    /** right after connecting (twice, the phone may not be ready for the first one) and whenever the photo changes */
    static void sendMyPhotoSoon() {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(700);
                sendMyPhoto();
                Thread.sleep(2500);
                sendMyPhoto();
            } catch (InterruptedException ignored) {
            }
        }, "qc-photo");
        t.setDaemon(true);
        t.start();
    }

    static void receivePeerPhoto(Map<String, Object> j) {
        final String id = peerId;
        if (id.isEmpty()) return;
        try {
            File f = peerPhotoFile(id);
            if ("true".equals(str(j.get("rm")))) {
                f.delete();
                peerPhotos.remove(id);
            } else {
                byte[] bytes = Base64.getDecoder().decode(str(j.get("d")).replaceAll("\\s", ""));
                java.awt.image.BufferedImage im = javax.imageio.ImageIO.read(new ByteArrayInputStream(bytes));
                if (im == null) return;
                f.getParentFile().mkdirs();
                Files.write(f.toPath(), bytes);
                peerPhotos.put(id, im);
            }
        } catch (Exception e) {
            return;
        }
        SwingUtilities.invokeLater(() -> {
            headerAvatar.photo = peerPhoto(peerId);
            headerAvatarLabel.repaint();
            deviceList.repaint();
        });
    }

    static void refreshProfileUi() {
        if (connected) {
            Thread t = new Thread(QuickChatDesktop::sendMyPhoto, "qc-photo");
            t.setDaemon(true);
            t.start();
        }
        if (profileAvatar != null) {
            profileAvatar.photo = myPhoto;
            profileAvatar.name = myName;
        }
        if (profileLabel != null) profileLabel.repaint();
        if (settingsDlg != null) settingsDlg.repaint();
    }

    // ---------------------------------------------------------------- UI
    // Material 3 colours, same tonal values as the phone app (baseline purple, seed #6750A4)
    static Color PRIMARY, PCONT, ONPCONT, TCONT, ONTCONT, LOW, HIGHEST, ONPRIM, OUTLINE;
    static Color BG, SIDEBAR, IN_BUBBLE, TEXT, SUBTLE, SURF, HOVER, FIELD, DISABLED, LINE, DLG;
    // BG = surface (chat area) | SIDEBAR = surfaceContainer (window) | IN_BUBBLE/SURF/FIELD = surfaceContainerHigh
    // TEXT = onSurface | SUBTLE = onSurfaceVariant | HOVER = secondaryContainer | LINE = outlineVariant
    static final int[] LIGHT = {0xFEF7FF, 0xF3EDF7, 0xECE6F0, 0x1D1B20, 0x49454F, 0xECE6F0, 0xE8DEF8, 0xECE6F0, 0xDDD7E1, 0xCAC4D0,
            0x6750A4, 0xEADDFF, 0x21005D, 0xFFD8E4, 0x31111D, 0xF7F2FA, 0xE6E0E9, 0xFFFFFF, 0x79747E, 0xE6DCF5};
    static final int[] DARK = {0x141218, 0x211F26, 0x2B2930, 0xE6E0E9, 0xCAC4D0, 0x2B2930, 0x4A4458, 0x2B2930, 0x3E3B43, 0x49454F,
            0xD0BCFF, 0x4F378B, 0xEADDFF, 0x633B48, 0xFFD8E4, 0x1D1B20, 0x36343B, 0x381E72, 0x938F99, 0x352C47};
    static boolean dark;
    static File themeFile;

    static Color[] pal() {
        return new Color[]{BG, SIDEBAR, IN_BUBBLE, TEXT, SUBTLE, SURF, HOVER, FIELD, DISABLED, LINE,
                PRIMARY, PCONT, ONPCONT, TCONT, ONTCONT, LOW, HIGHEST, ONPRIM, OUTLINE, DLG};
    }

    static void usePalette(boolean d) {
        dark = d;
        int[] p = d ? DARK : LIGHT;
        BG = new Color(p[0]);
        SIDEBAR = new Color(p[1]);
        IN_BUBBLE = new Color(p[2]);
        TEXT = new Color(p[3]);
        SUBTLE = new Color(p[4]);
        SURF = new Color(p[5]);
        HOVER = new Color(p[6]);
        FIELD = new Color(p[7]);
        DISABLED = new Color(p[8]);
        LINE = new Color(p[9]);
        PRIMARY = new Color(p[10]);
        PCONT = new Color(p[11]);
        ONPCONT = new Color(p[12]);
        TCONT = new Color(p[13]);
        ONTCONT = new Color(p[14]);
        LOW = new Color(p[15]);
        HIGHEST = new Color(p[16]);
        ONPRIM = new Color(p[17]);
        OUTLINE = new Color(p[18]);
        DLG = new Color(p[19]);
        try {   // tooltips = M3 "inverse surface"
            Color bg = d ? new Color(0xE6E0E9) : new Color(0x322F35), fg = d ? new Color(0x322F35) : new Color(0xF5EFF7);
            UIManager.put("ToolTip.background", bg);
            UIManager.put("ToolTip.foreground", fg);
            UIManager.put("ToolTip.border", BorderFactory.createEmptyBorder(5, 10, 5, 10));
        } catch (Throwable ignored) {
        }
    }

    static void recolor(Component c, Color[] from, Color[] to) {
        c.setForeground(mapColor(c.getForeground(), from, to));
        c.setBackground(mapColor(c.getBackground(), from, to));
        if (c instanceof Container) for (Component k : ((Container) c).getComponents()) recolor(k, from, to);
    }

    static Color mapColor(Color c, Color[] from, Color[] to) {
        if (c == null) return null;
        int rgb = c.getRGB() & 0xFFFFFF;
        for (int i = 0; i < from.length; i++) {
            if ((from[i].getRGB() & 0xFFFFFF) == rgb) return new Color(to[i].getRed(), to[i].getGreen(), to[i].getBlue(), c.getAlpha());
        }
        return c;
    }

    /** 0 = system, 1 = dark, 2 = light (same as the phone's Settings) */
    static int themeMode;
    static QcDialog settingsDlg;

    static void toggleTheme() {
        setThemeMode(dark ? 2 : 1);
    }

    static void setThemeMode(int mode) {
        themeMode = mode;
        try {
            Files.write(themeFile.toPath(), (mode == 1 ? "dark" : mode == 2 ? "light" : "system").getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
        boolean want = mode == 1 || (mode == 0 && systemDark());
        if (want != dark) applyDark(want);
        if (settingsDlg != null) settingsDlg.repaint();
    }

    /** OS dark mode (Windows registry / macOS defaults / GNOME gsettings); light when unknown */
    static boolean systemDark() {
        try {
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            String[] cmd;
            if (os.contains("win")) cmd = new String[]{"reg", "query", "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize", "/v", "AppsUseLightTheme"};
            else if (os.contains("mac")) cmd = new String[]{"defaults", "read", "-g", "AppleInterfaceStyle"};
            else cmd = new String[]{"gsettings", "get", "org.gnome.desktop.interface", "color-scheme"};
            Process pr = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String out;
            try (InputStream in = pr.getInputStream()) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] b = new byte[512];
                int n;
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
                out = bo.toString("UTF-8").toLowerCase(Locale.ROOT);
            }
            if (!pr.waitFor(3, TimeUnit.SECONDS)) pr.destroyForcibly();
            if (os.contains("win")) return out.contains("0x0");
            return out.contains("dark");
        } catch (Throwable e) {
            return false;
        }
    }

    static void applyDark(boolean toDark) {
        Color[] old = pal();
        Fade fade = new Fade();
        fade.img = new java.awt.image.BufferedImage(frame.getContentPane().getWidth(), frame.getContentPane().getHeight(),
                java.awt.image.BufferedImage.TYPE_INT_RGB);
        Graphics2D sg = fade.img.createGraphics();
        frame.getContentPane().paint(sg);
        sg.dispose();
        frame.setGlassPane(fade);
        fade.setVisible(true);
        usePalette(toDark);
        recolor(frame.getContentPane(), old, pal());
        if (settingsDlg != null) recolor(settingsDlg.getContentPane(), old, pal());
        javax.swing.Timer ft = new javax.swing.Timer(15, null);
        ft.addActionListener(e -> {
            fade.a -= 0.07f;
            if (fade.a <= 0f) {
                fade.setVisible(false);
                ft.stop();
            }
            fade.repaint();
        });
        ft.start();
        headerPanel.setBorder(headerBorder());
        deviceList.setSelectionBackground(HOVER);
        deviceList.setBackground(SIDEBAR);
        styleInput();
        chatScroll.getViewport().setBackground(BG);
        frame.repaint();
    }

    static javax.swing.border.Border headerBorder() {
        return BorderFactory.createEmptyBorder(0, 4, 0, 4);
    }

    static final String ICON_BUBBLE = "M48.27,85.75 L47.87,85.81 L47.43,85.83 L47.00,85.80 L46.60,85.72 L46.20,85.58 L45.80,85.39 L45.45,85.17 L45.12,84.90 L19.28,59.07 L18.82,58.57 L17.50,57.03 L16.93,56.27 L15.79,54.57 L15.24,53.63 L14.83,52.86 L14.29,51.73 L13.78,50.53 L13.50,49.77 L13.07,48.47 L12.59,46.60 L12.42,45.80 L12.19,44.33 L12.04,42.83 L12.00,41.93 L12.00,40.13 L12.04,39.27 L12.19,37.63 L12.45,36.03 L12.66,35.07 L12.97,33.87 L13.28,32.87 L13.72,31.63 L14.07,30.78 L14.70,29.40 L15.14,28.57 L15.99,27.10 L16.49,26.33 L17.32,25.20 L18.26,24.07 L19.27,22.95 L20.03,22.19 L21.07,21.27 L22.13,20.38 L23.20,19.59 L24.06,19.03 L25.80,18.02 L26.63,17.60 L27.93,17.01 L29.13,16.55 L30.27,16.16 L32.73,15.52 L34.13,15.27 L35.33,15.12 L36.27,15.04 L37.10,15.00 L59.17,15.00 L59.19,15.03 L44.07,21.54 L43.13,22.00 L37.63,22.00 L36.20,22.10 L35.27,22.21 L34.10,22.42 L32.40,22.86 L31.50,23.16 L30.63,23.50 L29.13,24.21 L28.00,24.86 L27.20,25.38 L26.31,26.03 L25.70,26.54 L24.93,27.22 L24.18,27.97 L23.00,29.34 L22.28,30.33 L21.90,30.91 L21.36,31.83 L20.98,32.57 L20.53,33.53 L20.29,34.13 L19.92,35.17 L19.62,36.20 L19.38,37.23 L19.16,38.60 L19.04,39.97 L19.00,40.67 L19.00,41.43 L19.04,42.13 L19.15,43.37 L19.28,44.20 L19.48,45.23 L19.77,46.33 L20.12,47.40 L20.36,48.03 L20.90,49.27 L21.46,50.37 L22.17,51.50 L23.07,52.74 L24.15,54.00 L42.67,72.53 L44.00,73.83 L44.01,63.20 L44.13,62.54 L44.37,61.93 L44.73,61.37 L45.17,60.89 L45.63,60.54 L46.17,60.26 L46.73,60.09 L47.30,60.01 L61.87,60.00 L62.97,59.93 L64.03,59.82 L65.13,59.64 L65.73,59.51 L66.67,59.27 L67.80,58.92 L68.73,58.57 L69.50,58.22 L70.67,57.64 L71.97,56.85 L73.17,55.99 L74.53,54.82 L75.13,54.22 L75.58,53.73 L76.53,52.61 L77.33,51.48 L78.15,50.13 L78.70,49.04 L79.12,48.10 L79.41,47.30 L79.77,46.17 L80.01,45.23 L80.15,44.60 L80.31,43.57 L80.46,42.00 L80.50,41.37 L80.50,40.63 L80.40,39.23 L80.30,38.37 L84.43,28.77 L84.50,28.83 L85.03,29.91 L85.46,30.83 L85.79,31.67 L86.29,33.10 L86.52,33.87 L86.98,35.73 L87.27,37.43 L87.46,39.33 L87.50,40.17 L87.50,41.90 L87.46,42.67 L87.27,44.57 L87.00,46.20 L86.54,48.07 L86.08,49.53 L85.44,51.20 L85.03,52.10 L84.53,53.10 L83.70,54.57 L82.96,55.70 L82.15,56.83 L80.93,58.28 L80.27,59.01 L79.52,59.77 L78.43,60.74 L77.30,61.67 L75.87,62.70 L74.80,63.37 L73.57,64.06 L71.67,64.96 L70.87,65.29 L69.33,65.82 L68.30,66.12 L67.37,66.35 L66.30,66.58 L64.83,66.80 L63.70,66.92 L62.47,67.00 L51.00,67.00 L51.00,82.33 L50.96,82.83 L50.85,83.33 L50.66,83.83 L50.40,84.30 L50.07,84.71 L49.69,85.07 L49.25,85.37 L48.77,85.60Z";
    static final String ICON_ARROW = "M82.51,13.49 L46.96,28.79 L61.81,34.19 L67.21,49.04Z";

    /** the phone's launcher icon: dark tile, cream chat bubble with an orange send arrow */
    static java.awt.image.BufferedImage appIcon(int n) {
        java.awt.image.BufferedImage im = new java.awt.image.BufferedImage(n, n, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = im.createGraphics();
        aa(g);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        g.setColor(new Color(0x2C1D14));
        g.fillRoundRect(0, 0, n, n, n * 7 / 25, n * 7 / 25);
        double k = n / 72.0;                     // visible 72 x 72 part of the 108 launcher grid
        g.scale(k, k);
        g.translate(-18, -18);
        g.translate(27.642, 28.432);             // same group transform as the launcher foreground
        g.scale(0.5298, 0.5298);
        g.setColor(new Color(0xE7E0D3));
        g.fill(svg(ICON_BUBBLE));
        g.setColor(new Color(0xB5683E));
        g.setStroke(new BasicStroke(5.6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.draw(svg(ICON_ARROW));
        g.dispose();
        return im;
    }
    static final Color[] AVATARS = {new Color(0x5DB975), new Color(0x4DC7E0), new Color(0xF75FB4), new Color(0xEE6C5F),
            new Color(0xA35BF0), new Color(0xF2A33A), new Color(0x5C8DF6), new Color(0x26A69A)};
    static Font baseFont;
    static JTextArea input;
    static JScrollPane inputScroll;
    static JPanel chatBox, emptyHint;
    static JScrollPane chatScroll;
    static JLabel headerName, headerStatus;
    static AvatarIcon headerAvatar;
    static JLabel headerAvatarLabel;
    static JPanel side;
    static boolean sidebarOpen = true, lastNarrow;
    static javax.swing.Timer sideTimer, pulseTimer;
    static TrayIcon tray;
    static boolean toTray = true, trayTold;
    static File winFile;
    static CircleBtn btnAttach, btnSendText;
    static volatile String peerName = "";
    static final Map<String, Bubble> byUid = new ConcurrentHashMap<>();
    static JPanel headerPanel;
    static Font emojiFont;
    static int unread;

    static Font sysFont;

    /** phone font if it has every glyph of the text (emoji, symbols, other scripts use the system font) */
    static Font fontFor(int style, float size, String text) {
        return (baseFont.canDisplayUpTo(text) == -1 ? baseFont : sysFont).deriveFont(style, size);
    }

    static Font sysFont(int style, float size) {
        return sysFont.deriveFont(style, size);
    }

    static Font font(int style, float size) {
        if ((style & Font.BOLD) != 0 && boldFont != null) return boldFont.deriveFont(style & ~Font.BOLD, size);
        return baseFont.deriveFont(style, size);
    }

    /** medium weight (phone's titles / buttons) */
    static Font fontM(float size) {
        return (medFont != null ? medFont : baseFont).deriveFont(Font.PLAIN, size);
    }

    static Font boldFont, medFont;

    static void pickFont() {
        Set<String> have = new HashSet<>(Arrays.asList(
                GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()));
        String name = Font.SANS_SERIF;
        for (String n : new String[]{"Segoe UI", "Google Sans", "Noto Sans", "Ubuntu", "Cantarell"}) {
            if (have.contains(n)) {
                name = n;
                break;
            }
        }
        baseFont = new Font(name, Font.PLAIN, 14);
        String en = Font.SANS_SERIF;
        for (String n : new String[]{"Segoe UI Emoji", "Noto Color Emoji", "Apple Color Emoji", "Symbola", "DejaVu Sans"}) {
            if (have.contains(n)) {
                en = n;
                break;
            }
        }
        emojiFont = new Font(en, Font.PLAIN, 20);
        sysFont = baseFont;
        try (InputStream is = QuickChatDesktop.class.getResourceAsStream("/gsf.ttf")) {   // same font as the phone app
            if (is != null) {
                Font f = Font.createFont(Font.TRUETYPE_FONT, is);
                GraphicsEnvironment.getLocalGraphicsEnvironment().registerFont(f);
                baseFont = f.deriveFont(Font.PLAIN, 14f);
            }
        } catch (Exception ignored) {
        }
        for (String n : new String[]{"gsf-medium.ttf", "gsf-bold.ttf"}) {
            try (InputStream is = QuickChatDesktop.class.getResourceAsStream("/" + n)) {
                if (is == null) continue;
                Font f = Font.createFont(Font.TRUETYPE_FONT, is);
                if (n.contains("medium")) medFont = f.deriveFont(Font.PLAIN, 14f);
                else boldFont = f.deriveFont(Font.PLAIN, 14f);
            } catch (Exception ignored) {
            }
        }
    }

    static Color avatarColor(String s) {
        return AVATARS[Math.abs(s == null ? 0 : s.hashCode()) % AVATARS.length];
    }

    static void aa(Graphics2D g) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
    }

    // ================================================================ Android icons (same vector paths as the phone app)
    static final String IC_ADD = "M13,7h-2v4L7,11v2h4v4h2v-4h4v-2h-4L13,7zM12,2C6.48,2 2,6.48 2,12s4.48,10 10,10 10,-4.48 10,-10S17.52,2 12,2zM12,20c-4.41,0 -8,-3.59 -8,-8s3.59,-8 8,-8 8,3.59 8,8 -3.59,8 -8,8z";
    static final String IC_BACK = "M20,11H7.83l5.59,-5.59L12,4l-8,8 8,8 1.41,-1.41L7.83,13H20v-2z";
    static final String IC_MORE = "M12,8c1.1,0 2,-0.9 2,-2s-0.9,-2 -2,-2 -2,0.9 -2,2 0.9,2 2,2zM12,10c-1.1,0 -2,0.9 -2,2s0.9,2 2,2 2,-0.9 2,-2 -0.9,-2 -2,-2zM12,16c-1.1,0 -2,0.9 -2,2s0.9,2 2,2 2,-0.9 2,-2 -0.9,-2 -2,-2z";
    static final String IC_EMOJI = "M11.99,2C6.47,2 2,6.48 2,12s4.47,10 9.99,10C17.52,22 22,17.52 22,12S17.52,2 11.99,2zM12,20c-4.42,0 -8,-3.58 -8,-8s3.58,-8 8,-8 8,3.58 8,8 -3.58,8 -8,8zM15.5,11c0.83,0 1.5,-0.67 1.5,-1.5S16.33,8 15.5,8 14,8.67 14,9.5s0.67,1.5 1.5,1.5zM8.5,11c0.83,0 1.5,-0.67 1.5,-1.5S9.33,8 8.5,8 7,8.67 7,9.5 7.67,11 8.5,11zM12,17.5c2.33,0 4.31,-1.46 5.11,-3.5h-1.67c-0.69,1.19 -1.97,2 -3.44,2s-2.75,-0.81 -3.44,-2H6.89c0.8,2.04 2.78,3.5 5.11,3.5z";
    static final String IC_GALLERY = "M7,3h10c2.2,0 4,1.8 4,4v10c0,2.2 -1.8,4 -4,4H7c-2.2,0 -4,-1.8 -4,-4V7c0,-2.2 1.8,-4 4,-4zM7,5c-1.1,0 -2,0.9 -2,2v10c0,1.1 0.9,2 2,2h10c1.1,0 2,-0.9 2,-2V7c0,-1.1 -0.9,-2 -2,-2zM14.14,11.86l-3,3.87L9,13.14L6.6,16.6c-0.2,0.3 0,0.4 0.4,0.4h10c0.4,0 0.6,-0.3 0.4,-0.6z";
    static final String IC_SEND = "M2.01,21L23,12 2.01,3 2,10l15,2 -15,2z";
    static final String IC_DELETE = "M4,6.5H20M9,6.5V4.5H15V6.5M6.5,6.5V18.5A2,2 0 0 0 8.5,20.5H15.5A2,2 0 0 0 17.5,18.5V6.5M10,10.5V16.5M14,10.5V16.5";
    static final String IC_COPY = "M16,1L4,1c-1.1,0 -2,0.9 -2,2v14h2L4,3h12L16,1zM19,5L8,5c-1.1,0 -2,0.9 -2,2v14c0,1.1 0.9,2 2,2h11c1.1,0 2,-0.9 2,-2L21,7c0,-1.1 -0.9,-2 -2,-2zM19,21L8,21L8,7h11v14z";
    static final String IC_CLOSE = "M19,6.41L17.59,5 12,10.59 6.41,5 5,6.41 10.59,12 5,17.59 6.41,19 12,13.41 17.59,19 19,17.59 13.41,12z";
    static final String IC_FILE = "M6,2c-1.1,0 -1.99,0.9 -1.99,2L4,20c0,1.1 0.89,2 1.99,2H18c1.1,0 2,-0.9 2,-2V8l-6,-6H6zM13,9V3.5L18.5,9H13z";
    static final String IC_FOLDER = "M10,4H4c-1.1,0 -1.99,0.9 -1.99,2L2,18c0,1.1 0.9,2 2,2h16c1.1,0 2,-0.9 2,-2V8c0,-1.1 -0.9,-2 -2,-2h-8l-2,-2z";
    static final String IC_LINK = "M3.9,12c0,-1.71 1.39,-3.1 3.1,-3.1h4V7H7c-2.76,0 -5,2.24 -5,5s2.24,5 5,5h4v-1.9H7c-1.71,0 -3.1,-1.39 -3.1,-3.1zM8,13h8v-2H8v2zM17,7h-4v1.9h4c1.71,0 3.1,1.39 3.1,3.1s-1.39,3.1 -3.1,3.1h-4V17h4c2.76,0 5,-2.24 5,-5s-2.24,-5 -5,-5z";
    static final String IC_IMAGE = "M21,19V5c0,-1.1 -0.9,-2 -2,-2H5c-1.1,0 -2,0.9 -2,2v14c0,1.1 0.9,2 2,2h14c1.1,0 2,-0.9 2,-2zM8.5,13.5l2.5,3.01L14.5,12l4.5,6H5l3.5,-4.5z";
    static final String IC_VIDEO = "M17,10.5V7c0,-0.55 -0.45,-1 -1,-1H4c-0.55,0 -1,0.45 -1,1v10c0,0.55 0.45,1 1,1h12c0.55,0 1,-0.45 1,-1v-3.5l4,4v-11l-4,4z";
    static final String IC_AUDIO = "M12,3v10.55c-0.59,-0.34 -1.27,-0.55 -2,-0.55 -2.21,0 -4,1.79 -4,4s1.79,4 4,4 4,-1.79 4,-4V7h4V3h-6z";
    static final String IC_APK = "M6,18c0,0.55 0.45,1 1,1h1v3.5c0,0.83 0.67,1.5 1.5,1.5s1.5,-0.67 1.5,-1.5V19h2v3.5c0,0.83 0.67,1.5 1.5,1.5s1.5,-0.67 1.5,-1.5V19h1c0.55,0 1,-0.45 1,-1V8H6v10zM3.5,8C2.67,8 2,8.67 2,9.5v7c0,0.83 0.67,1.5 1.5,1.5S5,17.33 5,16.5v-7C5,8.67 4.33,8 3.5,8zM20.5,8c-0.83,0 -1.5,0.67 -1.5,1.5v7c0,0.83 0.67,1.5 1.5,1.5s1.5,-0.67 1.5,-1.5v-7c0,-0.83 -0.67,-1.5 -1.5,-1.5zM15.53,2.16l1.3,-1.3c0.2,-0.2 0.2,-0.51 0,-0.71 -0.2,-0.2 -0.51,-0.2 -0.71,0l-1.48,1.48C13.85,1.23 12.95,1 12,1c-0.96,0 -1.86,0.23 -2.66,0.63L7.85,0.15c-0.2,-0.2 -0.51,-0.2 -0.71,0 -0.2,0.2 -0.2,0.51 0,0.71l1.31,1.31C6.97,3.26 6,5.01 6,7h12c0,-1.99 -0.97,-3.75 -2.47,-4.84zM10,5H9V4h1v1zM15,5h-1V4h1v1z";
    static final String IC_PIN = "M14,4v5c0,1.12 0.37,2.16 1,3H9c0.65,-0.86 1,-1.9 1,-3V4H14M17,2H7C6.45,2 6,2.45 6,3c0,0.55 0.45,1 1,1c0,0 0,0 0,0l1,0v5c0,1.66 -1.34,3 -3,3v2h5.97v7l1,1l1,-1v-7H19v-2c0,0 0,0 0,0c-1.66,0 -3,-1.34 -3,-3V4l1,0c0,0 0,0 0,0c0.55,0 1,-0.45 1,-1C18,2.45 17.55,2 17,2L17,2z";
    static final String IC_EDIT = "M3,17.25V21h3.75L17.81,9.94l-3.75,-3.75L3,17.25zM20.71,7.04c0.39,-0.39 0.39,-1.02 0,-1.41l-2.34,-2.34c-0.39,-0.39 -1.02,-0.39 -1.41,0l-1.83,1.83 3.75,3.75 1.83,-1.83z";
    static final String IC_CHECK = "M9,16.17L4.83,12l-1.42,1.41L9,19 21,7l-1.41,-1.41z";
    // Google Material Icons (official set, "outlined" theme, from the @material-design-icons/svg package)
    static final String MI_UPLOAD_FILE = "M14 2H6c-1.1 0-1.99.9-1.99 2L4 20c0 1.1.89 2 1.99 2H18c1.1 0 2-.9 2-2V8l-6-6zm4 18H6V4h7v5h5v11zM8 15.01l1.41 1.41L11 14.84V19h2v-4.16l1.59 1.59L16 15.01 12.01 11 8 15.01z";
    static final String MI_FOLDER_UPLOAD = "M20 6h-8l-2-2H4c-1.1 0-1.99.9-1.99 2L2 18c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V8c0-1.1-.9-2-2-2zm0 12H4V6h5.17l2 2H20v10zM9.41 14.42 11 12.84V17h2v-4.16l1.59 1.59L16 13.01 12.01 9 8 13.01l1.41 1.41z";
    static final String MI_SEARCH = "M15.5 14h-.79l-.28-.27A6.471 6.471 0 0 0 16 9.5 6.5 6.5 0 1 0 9.5 16c1.61 0 3.09-.59 4.23-1.57l.27.28v.79l5 4.99L20.49 19l-4.99-5zm-6 0C7.01 14 5 11.99 5 9.5S7.01 5 9.5 5 14 7.01 14 9.5 11.99 14 9.5 14z";
    static final String MI_CLOSE = "M19 6.41 17.59 5 12 10.59 6.41 5 5 6.41 10.59 12 5 17.59 6.41 19 12 13.41 17.59 19 19 17.59 13.41 12 19 6.41z";
    static final String MI_IMAGE = "M19 5v14H5V5h14m0-2H5c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h14c1.1 0 2-.9 2-2V5c0-1.1-.9-2-2-2zm-4.86 8.86-3 3.87L9 13.14 6 17h12l-3.86-5.14z";
    static final String MI_VIDEOCAM = "M15 8v8H5V8h10m1-2H4c-.55 0-1 .45-1 1v10c0 .55.45 1 1 1h12c.55 0 1-.45 1-1v-3.5l4 4v-11l-4 4V7c0-.55-.45-1-1-1z";
    static final String MI_AUDIO = "M12 3v10.55c-.59-.34-1.27-.55-2-.55-2.21 0-4 1.79-4 4s1.79 4 4 4 4-1.79 4-4V7h4V3h-6zm-2 16c-1.1 0-2-.9-2-2s.9-2 2-2 2 .9 2 2-.9 2-2 2z";
    static final String MI_DESCRIPTION = "M8 16h8v2H8zm0-4h8v2H8zm6-10H6c-1.1 0-2 .9-2 2v16c0 1.1.89 2 1.99 2H18c1.1 0 2-.9 2-2V8l-6-6zm4 18H6V4h7v5h5v11z";
    static final String MI_LINK = "M17 7h-4v2h4c1.65 0 3 1.35 3 3s-1.35 3-3 3h-4v2h4c2.76 0 5-2.24 5-5s-2.24-5-5-5zm-6 8H7c-1.65 0-3-1.35-3-3s1.35-3 3-3h4V7H7c-2.76 0-5 2.24-5 5s2.24 5 5 5h4v-2zm-3-4h8v2H8z";
    static final String MI_ANDROID = "m17.6 9.48 1.84-3.18c.16-.31.04-.69-.26-.85a.637.637 0 0 0-.83.22l-1.88 3.24a11.463 11.463 0 0 0-8.94 0L5.65 5.67a.643.643 0 0 0-.87-.2c-.28.18-.37.54-.22.83L6.4 9.48A10.78 10.78 0 0 0 1 18h22a10.78 10.78 0 0 0-5.4-8.52zM7 15.25a1.25 1.25 0 1 1 0-2.5 1.25 1.25 0 0 1 0 2.5zm10 0a1.25 1.25 0 1 1 0-2.5 1.25 1.25 0 0 1 0 2.5z";
    static final String MI_PERM_MEDIA = "M2 6H0v5h.01L0 20c0 1.1.9 2 2 2h18v-2H2V6zm5 9h14l-3.5-4.5-2.5 3.01L11.5 9zM22 4h-8l-2-2H6c-1.1 0-1.99.9-1.99 2L4 16c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V6c0-1.1-.9-2-2-2zm0 12H6V4h5.17l1.41 1.41.59.59H22v10z";
    static final String MI_FOLDER = "m9.17 6 2 2H20v10H4V6h5.17M10 4H4c-1.1 0-1.99.9-1.99 2L2 18c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V8c0-1.1-.9-2-2-2h-8l-2-2z";
    static final String MI_PLAY = "M8 5v14l11-7z";
    static final String MI_WIFI = "M1 9l2 2c4.97-4.97 13.03-4.97 18 0l2-2C16.93 2.93 7.08 2.93 1 9zm8 8l3 3 3-3c-1.65-1.66-4.34-1.66-6 0zm-4-4l2 2c2.76-2.76 7.24-2.76 10 0l2-2C15.14 9.14 8.87 9.14 5 13z";

    /** M3 state layer: smooth hover (8 %) and pressed (12 %) overlay, painted inside the shape of the control. No ripple, no offset circle. */
    static class StateLayer {
        final JComponent c;
        float hv, pr;
        boolean hovT, prT;
        javax.swing.Timer t;

        StateLayer(JComponent c) {
            this.c = c;
            c.addMouseListener(new java.awt.event.MouseAdapter() {
                public void mouseEntered(java.awt.event.MouseEvent e) {
                    hovT = true;
                    go();
                }

                public void mouseExited(java.awt.event.MouseEvent e) {
                    hovT = false;
                    prT = false;
                    go();
                }

                public void mousePressed(java.awt.event.MouseEvent e) {
                    if (SwingUtilities.isLeftMouseButton(e)) {
                        prT = true;
                        go();
                    }
                }

                public void mouseReleased(java.awt.event.MouseEvent e) {
                    prT = false;
                    go();
                }
            });
        }

        void go() {
            if (t == null) {
                t = new javax.swing.Timer(16, e -> {
                    float th = hovT ? 1f : 0f, tp = prT ? 1f : 0f;
                    hv = hv + Math.max(-0.2f, Math.min(0.2f, th - hv));
                    pr = pr + Math.max(-0.2f, Math.min(0.2f, tp - pr));
                    c.repaint();
                    if (hv == th && pr == tp) t.stop();
                });
            }
            if (!t.isRunning()) t.start();
        }

        /** paints the overlay clipped to the control's own shape */
        void paint(Graphics2D g0, Shape s, Color col) {
            if (!c.isEnabled() || (hv <= 0.001f && pr <= 0.001f)) return;
            int a = Math.round(20 * hv + 11 * pr);
            if (a <= 0) return;
            Graphics2D g = (Graphics2D) g0.create();
            aa(g);
            g.setColor(alpha(col, Math.min(255, a)));
            g.fill(s);
            g.dispose();
        }
    }

    /** device pixel scale of a Graphics2D (1.0 normally, 1.25 / 1.5 / 2.0 on a scaled Windows display) */
    static double devScale(Graphics2D g) {
        java.awt.geom.AffineTransform t = g.getTransform();
        double s = Math.hypot(t.getScaleX(), t.getShearY());
        return s <= 0 ? 1.0 : s;
    }

    static final Map<java.awt.image.BufferedImage, Map<Integer, java.awt.image.BufferedImage>> CIRCLES =
            Collections.synchronizedMap(new WeakHashMap<>());

    /** round, anti-aliased, high quality version of a photo at exactly px x px device pixels (stepwise downscale, cached) */
    static java.awt.image.BufferedImage circlePhoto(java.awt.image.BufferedImage src, int px) {
        Map<Integer, java.awt.image.BufferedImage> m = CIRCLES.computeIfAbsent(src, k -> new HashMap<>());
        synchronized (m) {
            java.awt.image.BufferedImage done = m.get(px);
            if (done != null) return done;
            int side = Math.min(src.getWidth(), src.getHeight());
            java.awt.image.BufferedImage cur = new java.awt.image.BufferedImage(side, side, java.awt.image.BufferedImage.TYPE_INT_ARGB);
            Graphics2D cg = cur.createGraphics();
            cg.drawImage(src, 0, 0, side, side, (src.getWidth() - side) / 2, (src.getHeight() - side) / 2,
                    (src.getWidth() + side) / 2, (src.getHeight() + side) / 2, null);
            cg.dispose();
            while (cur.getWidth() / 2 >= px) {                 // halve until close to the target: no aliasing, no mush
                int n = cur.getWidth() / 2;
                java.awt.image.BufferedImage h = new java.awt.image.BufferedImage(n, n, java.awt.image.BufferedImage.TYPE_INT_ARGB);
                Graphics2D hg = h.createGraphics();
                hg.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                hg.drawImage(cur, 0, 0, n, n, null);
                hg.dispose();
                cur = h;
            }
            java.awt.image.BufferedImage out = new java.awt.image.BufferedImage(px, px, java.awt.image.BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = out.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setColor(Color.WHITE);
            g.fill(new Ellipse2D.Double(0, 0, px, px));              // anti-aliased circular mask (a plain clip is jagged)
            g.setComposite(AlphaComposite.SrcIn);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.drawImage(cur, 0, 0, px, px, null);
            g.dispose();
            m.put(px, out);
            return out;
        }
    }

    /**
     * stroked icon whose lines are snapped to whole device pixels (a 1.9 px line on a half pixel is what made the bin look blurry).
     * Straight segments land on the pixel grid, curve control points move with their end points.
     */
    static void icSnap(Graphics2D g0, String path, double cx, double cy, double size, Color c, double sw) {
        Graphics2D g = (Graphics2D) g0.create();
        aa(g);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        double s = devScale(g);
        java.awt.geom.AffineTransform t = new java.awt.geom.AffineTransform(g.getTransform());
        t.translate(cx - size / 2, cy - size / 2);
        t.scale(size / 24, size / 24);
        int wpx = (int) Math.max(1, Math.round(sw * size / 24 * s));
        double off = (wpx % 2 == 0) ? 0 : 0.5;
        Path2D.Double out = new Path2D.Double();
        double[] p = new double[6];
        double dx = 0, dy = 0;                                 // shift applied to the previous end point
        for (java.awt.geom.PathIterator it = svg(path).getPathIterator(t); !it.isDone(); it.next()) {
            int k = it.currentSegment(p);
            switch (k) {
                case java.awt.geom.PathIterator.SEG_MOVETO:
                case java.awt.geom.PathIterator.SEG_LINETO: {
                    double nx = Math.round(p[0] - off) + off, ny = Math.round(p[1] - off) + off;
                    dx = nx - p[0];
                    dy = ny - p[1];
                    if (k == java.awt.geom.PathIterator.SEG_MOVETO) out.moveTo(nx, ny);
                    else out.lineTo(nx, ny);
                    break;
                }
                case java.awt.geom.PathIterator.SEG_CUBICTO: {
                    double nx = Math.round(p[4] - off) + off, ny = Math.round(p[5] - off) + off;
                    out.curveTo(p[0] + dx, p[1] + dy, p[2] + (nx - p[4]), p[3] + (ny - p[5]), nx, ny);
                    dx = nx - p[4];
                    dy = ny - p[5];
                    break;
                }
                case java.awt.geom.PathIterator.SEG_CLOSE:
                    out.closePath();
                    break;
                default:
                    break;
            }
        }
        g.setTransform(new java.awt.geom.AffineTransform());
        g.setColor(c);
        g.setStroke(new BasicStroke(wpx, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.draw(out);
        g.dispose();
    }
    static final String R_CIRCLE = "M20,12A8,8 0 1,1 4,12A8,8 0 1,1 20,12Z";
    static final String R_TICK1 = "M8.3,12.3L10.9,14.9L15.9,9.5";
    static final String R_BACKARC = "M12,6.71A6.4,6.4 0 1,0 12,17.29";
    static final String R_BACKFILL = "M12,6.71A6.4,6.4 0 1,0 12,17.29A6.4,6.4 0 0,1 12,6.71Z";
    static final String R_FRONT = "M22,12a6.4,6.4 0 1,0 -12.8,0a6.4,6.4 0 1,0 12.8,0Z";
    static final String R_TICK2 = "M3.3,12.3L5.1,14.1L8.1,10.4M13.3,12.3L15.1,14.1L18.1,10.4";
    static final Map<String, Path2D.Double> SVG = new HashMap<>();

    /** minimal SVG path parser (M L H V C S A Z, absolute + relative): the phone's vector drawables */
    static Path2D.Double svg(String d) {
        Path2D.Double cached = SVG.get(d);
        if (cached != null) return cached;
        Path2D.Double p = new Path2D.Double(Path2D.WIND_NON_ZERO);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("[MmLlHhVvCcSsZzAa]|-?(?:\\d+\\.?\\d*|\\.\\d+)").matcher(d);
        List<String> t = new ArrayList<>();
        while (m.find()) t.add(m.group());
        int i = 0;
        char cmd = 0;
        double cx = 0, cy = 0, sx = 0, sy = 0, lx = 0, ly = 0;
        while (i < t.size()) {
            String s = t.get(i);
            if (Character.isLetter(s.charAt(0))) {
                cmd = s.charAt(0);
                i++;
                if (cmd == 'Z' || cmd == 'z') {
                    p.closePath();
                    cx = sx;
                    cy = sy;
                }
                continue;
            }
            boolean rel = Character.isLowerCase(cmd);
            double ox = rel ? cx : 0, oy = rel ? cy : 0;
            switch (Character.toUpperCase(cmd)) {
                case 'M': {
                    double x = Double.parseDouble(t.get(i++)) + ox, y = Double.parseDouble(t.get(i++)) + oy;
                    p.moveTo(x, y);
                    cx = sx = x;
                    cy = sy = y;
                    cmd = rel ? 'l' : 'L';
                    lx = cx;
                    ly = cy;
                    break;
                }
                case 'L': {
                    double x = Double.parseDouble(t.get(i++)) + ox, y = Double.parseDouble(t.get(i++)) + oy;
                    p.lineTo(x, y);
                    cx = lx = x;
                    cy = ly = y;
                    break;
                }
                case 'H': {
                    double x = Double.parseDouble(t.get(i++)) + ox;
                    p.lineTo(x, cy);
                    cx = lx = x;
                    ly = cy;
                    break;
                }
                case 'V': {
                    double y = Double.parseDouble(t.get(i++)) + oy;
                    p.lineTo(cx, y);
                    cy = ly = y;
                    lx = cx;
                    break;
                }
                case 'C': {
                    double x1 = Double.parseDouble(t.get(i++)) + ox, y1 = Double.parseDouble(t.get(i++)) + oy,
                            x2 = Double.parseDouble(t.get(i++)) + ox, y2 = Double.parseDouble(t.get(i++)) + oy,
                            x = Double.parseDouble(t.get(i++)) + ox, y = Double.parseDouble(t.get(i++)) + oy;
                    p.curveTo(x1, y1, x2, y2, x, y);
                    lx = x2;
                    ly = y2;
                    cx = x;
                    cy = y;
                    break;
                }
                case 'S': {
                    double x2 = Double.parseDouble(t.get(i++)) + ox, y2 = Double.parseDouble(t.get(i++)) + oy,
                            x = Double.parseDouble(t.get(i++)) + ox, y = Double.parseDouble(t.get(i++)) + oy;
                    p.curveTo(2 * cx - lx, 2 * cy - ly, x2, y2, x, y);
                    lx = x2;
                    ly = y2;
                    cx = x;
                    cy = y;
                    break;
                }
                case 'A': {
                    double rx = Double.parseDouble(t.get(i++)), ry = Double.parseDouble(t.get(i++)),
                            rot = Double.parseDouble(t.get(i++));
                    boolean fa = Double.parseDouble(t.get(i++)) != 0, fs = Double.parseDouble(t.get(i++)) != 0;
                    double x = Double.parseDouble(t.get(i++)) + ox, y = Double.parseDouble(t.get(i++)) + oy;
                    arc(p, cx, cy, rx, ry, rot, fa, fs, x, y);
                    cx = lx = x;
                    cy = ly = y;
                    break;
                }
                default:
                    i++;
            }
        }
        SVG.put(d, p);
        return p;
    }

    static void arc(Path2D.Double p, double x1, double y1, double rx, double ry, double phiDeg, boolean fa, boolean fs, double x2, double y2) {
        if (rx == 0 || ry == 0) {
            p.lineTo(x2, y2);
            return;
        }
        rx = Math.abs(rx);
        ry = Math.abs(ry);
        double phi = Math.toRadians(phiDeg), cp = Math.cos(phi), sp = Math.sin(phi);
        double dx = (x1 - x2) / 2, dy = (y1 - y2) / 2;
        double x1p = cp * dx + sp * dy, y1p = -sp * dx + cp * dy;
        double l = x1p * x1p / (rx * rx) + y1p * y1p / (ry * ry);
        if (l > 1) {
            double k = Math.sqrt(l);
            rx *= k;
            ry *= k;
        }
        double num = rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p, den = rx * rx * y1p * y1p + ry * ry * x1p * x1p;
        double co = Math.sqrt(Math.max(0, num / den));
        if (fa == fs) co = -co;
        double cxp = co * rx * y1p / ry, cyp = -co * ry * x1p / rx;
        double cx = cp * cxp - sp * cyp + (x1 + x2) / 2, cy = sp * cxp + cp * cyp + (y1 + y2) / 2;
        double th1 = Math.atan2((y1p - cyp) / ry, (x1p - cxp) / rx);
        double th2 = Math.atan2((-y1p - cyp) / ry, (-x1p - cxp) / rx);
        double d = th2 - th1;
        if (fs && d < 0) d += 2 * Math.PI;
        else if (!fs && d > 0) d -= 2 * Math.PI;
        int segs = (int) Math.ceil(Math.abs(d) / (Math.PI / 2));
        double dd = d / segs, tq = 4.0 / 3 * Math.tan(dd / 4), a = th1;
        for (int k = 0; k < segs; k++) {
            double a2 = a + dd, c1 = Math.cos(a), s1 = Math.sin(a), c2 = Math.cos(a2), s2 = Math.sin(a2);
            double[] q = {c1 - tq * s1, s1 + tq * c1, c2 + tq * s2, s2 - tq * c2, c2, s2};
            double[] o = new double[6];
            for (int j = 0; j < 6; j += 2) {
                o[j] = cx + rx * q[j] * cp - ry * q[j + 1] * sp;
                o[j + 1] = cy + rx * q[j] * sp + ry * q[j + 1] * cp;
            }
            p.curveTo(o[0], o[1], o[2], o[3], o[4], o[5]);
            a = a2;
        }
    }

    /** filled vector icon, centred on (cx,cy), size in px (icons are drawn on a 24 x 24 grid) */
    static void ic(Graphics2D g0, String path, double cx, double cy, double size, Color c) {
        Graphics2D g = (Graphics2D) g0.create();
        aa(g);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        g.translate(cx - size / 2, cy - size / 2);
        g.scale(size / 24, size / 24);
        g.setColor(c);
        g.fill(svg(path));
        g.dispose();
    }

    /** outlined (stroked) vector icon, stroke width in 24-grid units */
    static void icS(Graphics2D g0, String path, double cx, double cy, double size, Color c, double sw) {
        Graphics2D g = (Graphics2D) g0.create();
        aa(g);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        g.translate(cx - size / 2, cy - size / 2);
        g.scale(size / 24, size / 24);
        g.setColor(c);
        g.setStroke(new BasicStroke((float) sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.draw(svg(path));
        g.dispose();
    }

    /** sent / delivered / read tick (ic_receipt_sent / _delivered / _read of the phone) */
    static void receipt(Graphics2D g0, int state, double cx, double cy, double size, Color surface) {
        if (state <= 0) {
            icS(g0, R_CIRCLE, cx, cy, size, SUBTLE, 1.6);
            icS(g0, R_TICK1, cx, cy, size, SUBTLE, 1.7);
        } else if (state == 1) {
            icS(g0, R_BACKARC, cx, cy, size, SUBTLE, 1.5);
            icS(g0, R_FRONT, cx, cy, size, SUBTLE, 1.5);
            icS(g0, R_TICK2, cx, cy, size, SUBTLE, 1.6);
        } else {
            ic(g0, R_BACKFILL, cx, cy, size, PRIMARY);
            icS(g0, R_FRONT, cx, cy, size, surface, 2.6);
            ic(g0, R_FRONT, cx, cy, size, PRIMARY);
            icS(g0, R_TICK2, cx, cy, size, surface, 1.7);
        }
    }

    static class RIcon implements Icon {
        int state;

        RIcon(int s) {
            state = s;
        }

        public int getIconWidth() {
            return 18;
        }

        public int getIconHeight() {
            return 18;
        }

        public void paintIcon(Component c, Graphics g, int x, int y) {
            receipt((Graphics2D) g, state, x + 9, y + 9, 18, BG);
        }
    }

    /** closed shape with four individual corner radii (grouped chat bubbles) */
    static Path2D.Float corners(float w, float h, float tl, float tr, float br, float bl) {
        final float k = 0.5523f;
        Path2D.Float p = new Path2D.Float();
        p.moveTo(tl, 0);
        p.lineTo(w - tr, 0);
        p.curveTo(w - tr + tr * k, 0, w, tr - tr * k, w, tr);
        p.lineTo(w, h - br);
        p.curveTo(w, h - br + br * k, w - br + br * k, h, w - br, h);
        p.lineTo(bl, h);
        p.curveTo(bl - bl * k, h, 0, h - bl + bl * k, 0, h - bl);
        p.lineTo(0, tl);
        p.curveTo(0, tl - tl * k, tl - tl * k, 0, tl, 0);
        p.closePath();
        return p;
    }

    static Color alpha(Color c, int a) {
        return new Color(c.getRed(), c.getGreen(), c.getBlue(), a);
    }

    static Color ERR() {
        return dark ? new Color(0xF2B8B5) : new Color(0xB3261E);
    }

    /** file tile colour by type (same table as the phone's Util.fileColor) */
    static Color fileColor(String ext) {
        String e = ext.toUpperCase(Locale.ROOT);
        if (e.equals("APK")) return new Color(0x2E9E57);
        if (Arrays.asList("JPG", "JPEG", "PNG", "GIF", "WEBP", "BMP", "HEIC").contains(e)) return new Color(0x00897B);
        if (Arrays.asList("MP4", "MKV", "MOV", "AVI", "WEBM", "3GP").contains(e)) return new Color(0xC2185B);
        if (Arrays.asList("MP3", "M4A", "WAV", "OGG", "OPUS", "FLAC", "AAC").contains(e)) return new Color(0x8E44AD);
        if (e.equals("PDF")) return new Color(0xD93025);
        if (e.startsWith("DOC") || e.equals("RTF") || e.equals("ODT")) return new Color(0x1A73E8);
        if (e.startsWith("XLS") || e.equals("CSV") || e.equals("ODS")) return new Color(0x188038);
        if (e.startsWith("PPT") || e.equals("ODP")) return new Color(0xE8710A);
        if (Arrays.asList("ZIP", "RAR", "7Z", "TAR", "GZ").contains(e)) return new Color(0xB98600);
        if (e.equals("TXT") || e.equals("MD") || e.equals("LOG")) return new Color(0x5F6368);
        return new Color(0x546E7A);
    }

    static String fileIcon(String ext) {
        String e = ext.toUpperCase(Locale.ROOT);
        if (e.equals("APK")) return IC_APK;
        if (Arrays.asList("JPG", "JPEG", "PNG", "GIF", "WEBP", "BMP", "HEIC").contains(e)) return IC_IMAGE;
        if (Arrays.asList("MP4", "MKV", "MOV", "AVI", "WEBM", "3GP").contains(e)) return IC_VIDEO;
        if (Arrays.asList("MP3", "M4A", "WAV", "OGG", "OPUS", "FLAC", "AAC").contains(e)) return IC_AUDIO;
        return IC_FILE;
    }

    /** rounded coloured file-type tile (56 px, radius 16) like the phone; pct >= 0 = ring with the percentage */
    static class FileTile extends JComponent {
        final String name, ext;
        int pct = -1;
        final int size;

        final boolean folder;

        FileTile(String name, int size) {
            this.name = name;
            this.size = size;
            folder = name.endsWith("/");
            ext = folder || !name.contains(".") ? "" : name.substring(name.lastIndexOf('.') + 1);
            setPreferredSize(new Dimension(size, size));
        }

        protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            aa(g);
            float r = size * 16f / 56f;
            g.setColor(folder ? new Color(0xE8A317) : fileColor(ext));
            g.fill(new RoundRectangle2D.Float(0, 0, size, size, 2 * r, 2 * r));
            double c = size / 2.0;
            if (pct >= 0) {
                double d = size * 38.0 / 56.0;
                g.setStroke(new BasicStroke(size * 3f / 56f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                g.setColor(new Color(255, 255, 255, 90));
                g.draw(new Ellipse2D.Double(c - d / 2, c - d / 2, d, d));
                g.setColor(Color.WHITE);
                g.draw(new java.awt.geom.Arc2D.Double(c - d / 2, c - d / 2, d, d, 90, -360.0 * Math.max(pct, 2) / 100.0, java.awt.geom.Arc2D.OPEN));
                g.setFont(font(Font.BOLD, 11));
                FontMetrics fm = g.getFontMetrics();
                String s = pct + "%";
                g.drawString(s, (float) (c - fm.stringWidth(s) / 2.0), (float) (c + (fm.getAscent() - fm.getDescent()) / 2.0));
            } else {
                String ic = folder ? IC_FOLDER : fileIcon(ext);
                boolean generic = !folder && ic == IC_FILE && !ext.isEmpty();
                String tag = ext.length() > 4 ? ext.substring(0, 4).toUpperCase() : ext.toUpperCase();
                ic(g, ic, c, generic ? c - size * 0.07 : c, size * 26.0 / 56.0, Color.WHITE);
                if (generic) {
                    g.setColor(Color.WHITE);
                    g.setFont(font(Font.BOLD, 10));
                    FontMetrics fm = g.getFontMetrics();
                    g.drawString(tag, (float) (c - fm.stringWidth(tag) / 2.0), size - 5);
                }
            }
            g.dispose();
        }
    }

    /** round avatar with the first letter (tonal = primaryContainer like the phone's header / peer list) */
    static class AvatarIcon implements Icon {
        final int size;
        int pad;
        boolean live, tonal;
        float phase;
        String name = "?";
        java.awt.image.BufferedImage photo;

        AvatarIcon(int size) {
            this.size = size;
        }

        AvatarIcon(int size, int pad) {
            this.size = size;
            this.pad = pad;
        }

        public int getIconWidth() {
            return size + 2 * pad;
        }

        public int getIconHeight() {
            return size + 2 * pad;
        }

        public void paintIcon(Component c, Graphics g0, int x, int y) {
            Graphics2D g = (Graphics2D) g0.create();
            aa(g);
            x += pad;
            y += pad;
            if (live) {                                   // soft green ring that pulses while connected
                float e = 1f - (1f - phase) * (1f - phase);
                int r = (int) (e * pad);
                g.setColor(new Color(0x1FB35A & 0xFFFFFF | ((int) (150 * (1 - phase)) << 24), true));
                g.setStroke(new BasicStroke(2f));
                g.drawOval(x - r, y - r, size + 2 * r, size + 2 * r);
            }
            if (photo != null) {
                // pre-rendered round photo at exactly the device pixel size, drawn on whole pixels = sharp at any display scaling
                double sc = devScale(g);
                int px = Math.max(1, (int) Math.round(size * sc));
                java.awt.image.BufferedImage ci = circlePhoto(photo, px);
                java.awt.geom.Point2D dp = g.getTransform().transform(new java.awt.geom.Point2D.Double(x, y), null);
                g.setTransform(new java.awt.geom.AffineTransform());
                g.drawImage(ci, (int) Math.round(dp.getX()), (int) Math.round(dp.getY()), null);
                g.dispose();
                return;
            }
            g.setColor(tonal ? PCONT : avatarColor(name));
            g.fillOval(x, y, size, size);
            g.setColor(tonal ? ONPCONT : Color.WHITE);
            String l = name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase();
            Font lf = tonal ? fontM(size * 0.4f) : font(Font.PLAIN, size * 0.45f);
            if (lf.canDisplayUpTo(l) != -1) lf = sysFont.deriveFont(Font.PLAIN, lf.getSize2D());   // other scripts (Hindi, ...)
            g.setFont(lf);
            FontMetrics fm = g.getFontMetrics();
            g.drawString(l, x + (size - fm.stringWidth(l)) / 2, y + (size + fm.getAscent() - fm.getDescent()) / 2);
            g.dispose();
        }
    }

    /** Material-style press ripple */
    static class Ripple {
        float x, y, p = 1f;
        javax.swing.Timer t;
        final JComponent c;

        Ripple(JComponent c) {
            this.c = c;
            c.addMouseListener(new java.awt.event.MouseAdapter() {
                public void mousePressed(java.awt.event.MouseEvent e) {
                    if (!c.isEnabled()) return;
                    x = e.getX();
                    y = e.getY();
                    p = 0f;
                    if (t != null) t.stop();
                    t = new javax.swing.Timer(15, a -> {
                        p += 15f / 420f;
                        if (p >= 1f) {
                            p = 1f;
                            t.stop();
                        }
                        c.repaint();
                    });
                    t.start();
                }
            });
        }

        void paint(Graphics2D g0, Shape clip, Color col) {
            if (p >= 1f) return;
            Graphics2D g = (Graphics2D) g0.create();
            g.clip(clip);
            float e = 1f - (1f - p) * (1f - p);
            float r = (float) (Math.hypot(c.getWidth(), c.getHeight()) * e);
            g.setColor(new Color(col.getRed(), col.getGreen(), col.getBlue(), (int) (60 * (1f - p))));
            g.fill(new Ellipse2D.Float(x - r, y - r, 2 * r, 2 * r));
            g.dispose();
        }
    }

    /** M3 button: filled (primary), tonal (surfaceContainerHighest, like bg_pill_btn) or text-only */
    static class PillBtn extends JButton {
        final int style;               // 0 text, 1 filled, 2 tonal
        StateLayer sl;

        PillBtn(String t, boolean filled) {
            this(t, filled ? 1 : 0);
        }

        PillBtn(String t, int style) {
            super(t);
            this.style = style;
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setOpaque(false);
            setFont(fontM(14));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setBorder(BorderFactory.createEmptyBorder(11, 18, 11, 18));
            sl = new StateLayer(this);
        }

        Color fg() {
            if (!isEnabled()) return alpha(TEXT, 97);
            return style == 1 ? ONPRIM : style == 2 ? TEXT : PRIMARY;
        }

        protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            aa(g);
            int w = getWidth(), h = getHeight();
            if (style == 1) {
                g.setColor(isEnabled() ? PRIMARY : alpha(TEXT, 31));
                g.fillRoundRect(0, 0, w, h, h, h);
            } else if (style == 2) {
                g.setColor(isEnabled() ? HIGHEST : alpha(TEXT, 31));
                g.fillRoundRect(0, 0, w, h, h, h);
            }
            sl.paint(g, new RoundRectangle2D.Float(0, 0, w, h, h, h), style == 1 ? ONPRIM : style == 2 ? TEXT : PRIMARY);
            g.dispose();
            setForeground(fg());
            super.paintComponent(g0);
        }
    }

    /** round icon button (48 px like the phone's ImageButtons). kind: 0 add, 1 send, 2 emoji, 3 theme, 4 delete, 5 menu, 6 gallery, 7 more */
    static class CircleBtn extends JButton {
        final int kind;
        StateLayer sl;
        float k = 1f;            // pop-in scale / fade (selection bar icons)

        CircleBtn(int kind) {
            this.kind = kind;
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setOpaque(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setPreferredSize(kind == 1 ? new Dimension(56, 56) : new Dimension(48, 48));
            sl = new StateLayer(this);
        }

        protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            aa(g);
            int w = getWidth(), h = getHeight();
            double cx = w / 2.0, cy = h / 2.0;
            boolean on = isEnabled();
            Color ink = on ? SUBTLE : alpha(TEXT, 97);
            if (k < 1f) {
                g.translate(cx, cy);
                g.scale(Math.max(0.01f, k), Math.max(0.01f, k));
                g.translate(-cx, -cy);
                g.setComposite(AlphaComposite.SrcOver.derive(Math.max(0f, Math.min(1f, k))));
            }
            if (kind == 1) {                       // send: tertiaryContainer circle
                g.setColor(on ? TCONT : alpha(TEXT, 31));
                g.fillOval(0, 0, w, h);
                sl.paint(g, new Ellipse2D.Double(0, 0, w, h), ONTCONT);
                ic(g, IC_SEND, cx, cy, 24, on ? ONTCONT : alpha(TEXT, 97));
            } else {
                int d = Math.min(w, h) - 8;            // state layer = one clean circle, the same one for hover and press
                sl.paint(g, new Ellipse2D.Double((w - d) / 2.0, (h - d) / 2.0, d, d), TEXT);
                switch (kind) {
                    case 0:
                        ic(g, IC_ADD, cx, cy, 24, ink);
                        break;
                    case 2:
                        ic(g, IC_EMOJI, cx, cy, 24, ink);
                        break;
                    case 6:
                        ic(g, IC_GALLERY, cx, cy, 24, ink);
                        break;
                    case 7:
                        ic(g, IC_MORE, cx, cy, 24, ink);
                        break;
                    case 4:
                        icSnap(g, IC_DELETE, cx, cy, 24, ink, 2.0);
                        break;
                    case 8:
                        ic(g, IC_CLOSE, cx, cy, 24, TEXT);
                        break;
                    case 9:
                        ic(g, IC_COPY, cx, cy, 24, ink);
                        break;
                    case 10:
                        ic(g, IC_FOLDER, cx, cy, 24, ink);
                        break;
                    case 11:
                        ic(g, IC_LINK, cx, cy, 24, ink);
                        break;
                    case 13:
                        ic(g, IC_PIN, cx, cy, 24, ink);
                        break;
                    case 14:                        // unpin: pin with a slash
                        ic(g, IC_PIN, cx, cy, 24, ink);
                        g.setColor(ink);
                        g.setStroke(new BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                        g.draw(new java.awt.geom.Line2D.Double(cx - 8, cy - 8, cx + 8, cy + 8));
                        break;
                    case 15:
                        ic(g, IC_EDIT, cx, cy, 24, ink);
                        break;
                    case 12:
                        ic(g, IC_BACK, cx, cy, 24, TEXT);
                        break;
                    case 5:                         // menu (hamburger)
                        g.setColor(TEXT);
                        g.setStroke(new BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                        g.draw(new java.awt.geom.Line2D.Double(cx - 8, cy - 6, cx + 8, cy - 6));
                        g.draw(new java.awt.geom.Line2D.Double(cx - 8, cy, cx + 8, cy));
                        g.draw(new java.awt.geom.Line2D.Double(cx - 8, cy + 6, cx + 8, cy + 6));
                        break;
                    default:
                        g.setColor(ink);
                        g.setStroke(new BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                        if (dark) {                 // sun (tap = light mode)
                            g.draw(new Ellipse2D.Double(cx - 5, cy - 5, 10, 10));
                            for (int i = 0; i < 8; i++) {
                                double a = i * Math.PI / 4;
                                g.draw(new java.awt.geom.Line2D.Double(cx + Math.cos(a) * 8, cy + Math.sin(a) * 8,
                                        cx + Math.cos(a) * 10.5, cy + Math.sin(a) * 10.5));
                            }
                        } else {                    // moon (tap = dark mode)
                            java.awt.geom.Area moon = new java.awt.geom.Area(new Ellipse2D.Double(cx - 9, cy - 9, 18, 18));
                            moon.subtract(new java.awt.geom.Area(new Ellipse2D.Double(cx - 2, cy - 12, 17, 17)));
                            g.fill(moon);
                        }
                }
            }
            g.dispose();
        }
    }

    /** thin rounded progress bar */
    static class Bar extends JProgressBar {
        Color fill, track;

        Bar() {
            super(0, 100);
            setOpaque(false);
            setBorderPainted(false);
            setPreferredSize(new Dimension(220, 4));
        }

        protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            aa(g);
            int h = getHeight();
            g.setColor(track);
            g.fillRoundRect(0, 0, getWidth(), h, h, h);
            int w = Math.max(h, getWidth() * getValue() / 100);
            g.setColor(fill);
            g.fillRoundRect(0, 0, w, h, h, h);
            g.dispose();
        }
    }

    /** the time + tick strip that slides open under a message (tap), like the phone */
    static class MetaStrip extends JPanel {
        final JLabel lab = new JLabel();
        final JPanel inner = new JPanel(null);
        float k = 0f;
        final int full = 22;
        javax.swing.Timer t;

        MetaStrip(boolean mine) {
            super(null);
            setOpaque(false);
            inner.setOpaque(false);
            inner.setLayout(new BorderLayout());
            lab.setFont(fontM(11));
            lab.setForeground(SUBTLE);
            lab.setIconTextGap(5);
            lab.setHorizontalTextPosition(SwingConstants.LEFT);
            lab.setHorizontalAlignment(mine ? SwingConstants.RIGHT : SwingConstants.LEFT);
            lab.setBorder(BorderFactory.createEmptyBorder(3, 6, 1, 6));
            inner.add(lab, BorderLayout.CENTER);
            add(inner);
        }

        public Dimension getPreferredSize() {
            Dimension d = lab.getPreferredSize();
            return new Dimension(d.width + 4, Math.round(full * k));
        }

        public void doLayout() {
            inner.setBounds(0, 0, getWidth(), full);
        }

        void set(boolean open, boolean animate) {
            if (t != null) t.stop();
            final float target = open ? 1f : 0f;
            if (!animate) {
                k = target;
                revalidate();
                return;
            }
            t = new javax.swing.Timer(15, null);
            t.addActionListener(e -> {
                k += (target > k ? 1 : -1) * 15f / 160f;
                if ((target == 1f && k >= 1f) || (target == 0f && k <= 0f)) k = target;
                if (k == target) t.stop();
                revalidate();
                if (getParent() != null) getParent().repaint();
                Container c = getParent();
                while (c != null && !(c instanceof JViewport)) c = c.getParent();
                if (c != null && k == target && open) scrollToEnd();
            });
            t.start();
        }
    }

    /** one chat message (text or file): grouped corners, primaryContainer (mine) / surfaceContainerHigh (theirs) */
    static class Bubble extends JPanel {
        final boolean mine;
        String uid;
        int state;                   // 0 sent, 1 delivered, 2 read (own messages only)
        long ms = System.currentTimeMillis();
        String time = new java.text.SimpleDateFormat("HH:mm").format(new Date());
        boolean skipAnim, joinPrev, joinNext, sel;
        float selK;
        final MetaStrip strip;
        final JPanel card;
        Bar pb;
        FileTile tile;
        JLabel fileSub;
        File saved;
        boolean failed;
        volatile Runnable onCancel;      // set while a transfer is running: click = cancel it
        String text = "";
        JPanel row;
        TextBody body;
        MediaTile mtile;                 // picture / video preview (single item or block of 2..4)
        List<Bubble> cluster;            // non-null while this bubble belongs to a picture block
        volatile java.awt.image.BufferedImage thumb;
        boolean thumbReq;

        /** transfer finished and it is a picture / video: show the picture itself instead of a file tile */
        void setupPreview() {
            if (mtile != null || saved == null || !isMediaFile(saved)) return;
            card.removeAll();
            card.setBorder(BorderFactory.createEmptyBorder(3, 3, 3, 3));
            mtile = new MediaTile(this);
            card.add(mtile, BorderLayout.CENTER);
            card.revalidate();
            card.repaint();
        }

        /** click on the picture (or on one tile of a block) = open the viewer there */
        boolean mediaClick(java.awt.event.MouseEvent e) {
            if (mtile == null) return false;
            Point p = SwingUtilities.convertPoint(this, e.getPoint(), mtile);
            if (p.x < 0 || p.y < 0 || p.x >= mtile.getWidth() || p.y >= mtile.getHeight()) return false;
            openViewerFor(mtile.items().get(mtile.hit(p)));
            return true;
        }

        Bubble(boolean mine) {
            this.mine = mine;
            setOpaque(false);
            setLayout(new BorderLayout(0, 0));
            card = new JPanel(new BorderLayout(0, 2)) {
                protected void paintComponent(Graphics g0) {
                    Graphics2D g = (Graphics2D) g0.create();
                    aa(g);
                    float big = 20, small = 6;
                    float tl = mine ? big : (joinPrev ? small : big), tr = mine ? (joinPrev ? small : big) : big,
                            br = mine ? (joinNext ? small : big) : big, bl = mine ? big : (joinNext ? small : big);
                    g.setColor(mine ? PCONT : IN_BUBBLE);
                    g.fill(corners(getWidth(), getHeight(), tl, tr, br, bl));
                    g.dispose();
                }
            };
            card.setOpaque(false);
            card.setBorder(BorderFactory.createEmptyBorder(9, 14, 9, 14));
            strip = new MetaStrip(mine);
            super.add(card, BorderLayout.CENTER);
            super.add(strip, BorderLayout.SOUTH);
            refreshMeta();
        }

        /** content goes into the rounded card */
        public void add(Component c, Object constraints) {
            card.add(c, constraints);
        }

        void setTime(long m) {
            ms = m;
            time = new java.text.SimpleDateFormat("HH:mm").format(new Date(m));
            refreshMeta();
        }

        void refreshMeta() {
            strip.lab.setText(failed ? "Failed  •  " + time : time);
            strip.lab.setForeground(failed ? ERR() : SUBTLE);
            strip.lab.setIcon(mine && !failed ? new RIcon(state) : null);
            strip.revalidate();
            strip.repaint();
        }

        void setState(int s) {
            if (s > state) {
                state = s;
                SwingUtilities.invokeLater(this::refreshMeta);
            }
        }

        void setProgress(int pct, long bps) {
            SwingUtilities.invokeLater(() -> {
                if (pb != null) pb.setValue(pct);
                if (tile != null) {
                    tile.pct = pct;
                    tile.repaint();
                }
                if (fileSub != null && !failed) fileSub.setText(humanSize(bps) + "/s");
            });
        }

        float anim = 1f;

        void startAnim() {
            anim = 0f;
            javax.swing.Timer t = new javax.swing.Timer(15, null);
            t.addActionListener(e -> {
                anim += 15f / 260f;
                if (anim >= 1f) {
                    anim = 1f;
                    t.stop();
                }
                if (getParent() != null) getParent().repaint();
            });
            t.start();
        }

        public void paint(Graphics g0) {
            if (anim >= 1f) {
                super.paint(g0);
                return;
            }
            Graphics2D g = (Graphics2D) g0.create();
            float k = 1f - anim;
            float e = 1f - k * k * k;
            g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, Math.max(0.02f, e)));
            g.translate(0, k * (mine ? 26 : 14));
            super.paint(g);
            g.dispose();
        }

        void setProgress(int pct) {
            SwingUtilities.invokeLater(() -> {
                if (pb != null) pb.setValue(pct);
                if (tile != null) {
                    tile.pct = pct;
                    tile.repaint();
                }
            });
        }

        void done(File f) {
            saved = f;
            onCancel = null;
            if (f != null) histAdd("F", mine, text, f.getAbsolutePath());
            SwingUtilities.invokeLater(() -> {
                if (pb != null) {
                    pb.setValue(100);
                    pb.setVisible(false);
                }
                if (tile != null) {
                    tile.pct = -1;
                    tile.repaint();
                }
                if (fileSub != null) fileSub.setText(fileSizeText);
                if (f != null) setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                if (f != null && isMediaFile(f)) {
                    setupPreview();
                    rebuildClusters();
                }
            });
        }

        String fileSizeText = "";

        void fail() {
            failed = true;
            onCancel = null;
            SwingUtilities.invokeLater(() -> {
                if (pb != null) pb.setVisible(false);
                if (tile != null) {
                    tile.pct = -1;
                    tile.repaint();
                }
                if (fileSub != null) {
                    fileSub.setText("Failed");
                    fileSub.setForeground(ERR());
                }
                refreshMeta();
            });
        }
    }

    // ================================================================ M3 popup menu + dialog (phone look)
    static void shadow(Graphics2D g, float x, float y, float w, float h, float r, int layers) {
        for (int i = layers; i >= 1; i--) {
            g.setColor(new Color(0, 0, 0, Math.max(2, 22 / layers - 0) * 1));
            g.fill(new RoundRectangle2D.Float(x - i, y - i + 2, w + 2 * i, h + 2 * i, r + 2 * i, r + 2 * i));
        }
    }

    /** M3 menu surface: rounded, surfaceContainer, soft shadow */
    static class QcMenu extends JPopupMenu {
        QcMenu() {
            setOpaque(false);
            setBorder(BorderFactory.createEmptyBorder(14, 10, 16, 10));
            setLightWeightPopupEnabled(true);
        }

        protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            aa(g);
            float x = 10, y = 12, w = getWidth() - 20, h = getHeight() - 28;
            g.setColor(DLG);
            g.fill(new RoundRectangle2D.Float(x, y, w, h, 12, 12));
            g.dispose();
        }
    }

    static class QcItem extends JMenuItem {
        final String icon;
        final boolean stroke;
        final StateLayer sl;

        QcItem(String text, String icon, boolean stroke, Runnable r) {
            super(text);
            this.icon = icon;
            this.stroke = stroke;
            sl = new StateLayer(this);
            setOpaque(false);
            setBorder(null);
            setFont(font(Font.PLAIN, 15));
            addActionListener(e -> r.run());
            int tw = getFontMetrics(getFont()).stringWidth(text);
            setPreferredSize(new Dimension(Math.max(168, 16 + 24 + 14 + tw + 24), 48));
        }

        protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            aa(g);
            RoundRectangle2D.Float pill = new RoundRectangle2D.Float(6, 2, getWidth() - 12, getHeight() - 4, getHeight() - 4, getHeight() - 4);
            sl.paint(g, pill, TEXT);
            if (getModel().isArmed() && sl.hv < 0.01f) {          // keyboard focus in the menu
                g.setColor(alpha(TEXT, 20));
                g.fill(pill);
            }
            if (stroke) icS(g, icon, 28, getHeight() / 2.0, 24, SUBTLE, 1.9);
            else ic(g, icon, 28, getHeight() / 2.0, 24, SUBTLE);
            g.setColor(TEXT);
            g.setFont(getFont());
            FontMetrics fm = g.getFontMetrics();
            g.drawString(getText(), 54, (getHeight() + fm.getAscent() - fm.getDescent()) / 2);
            g.dispose();
        }
    }

    /** M3 alert dialog (surfaceContainerHigh, radius 28, title + text + text buttons) / sheet */
    /**
     * Dialog drawn INSIDE the main window (no second OS window), so there is no transparent-window
     * square / grey / white corner behind it on any Windows / Java version. Modal: open() returns after dispose().
     */
    static class QcDialog extends JComponent {
        final JPanel content = new JPanel(new BorderLayout());
        final JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        final JPanel panel;
        boolean result;
        int fixedWidth, panelH = 100;
        float k = 1f;
        boolean isOpen;
        JButton defBtn;
        javax.swing.Timer animT;
        SecondaryLoop loop;
        Component prevFocus;
        final List<java.awt.event.WindowAdapter> closers = new ArrayList<>();
        final java.awt.event.ComponentAdapter follow = new java.awt.event.ComponentAdapter() {
            public void componentResized(java.awt.event.ComponentEvent e) {
                JLayeredPane lp = frame.getLayeredPane();
                setBounds(0, 0, lp.getWidth(), lp.getHeight());
                revalidate();
            }
        };

        QcDialog(Window owner, String title, int width) {
            final int m = 0;
            panel = new JPanel(new BorderLayout()) {
                protected void paintComponent(Graphics g0) {
                    Graphics2D g = (Graphics2D) g0.create();
                    aa(g);
                    g.setColor(DLG);
                    g.fill(new RoundRectangle2D.Float(0, 0, getWidth(), getHeight(), 56, 56));
                    g.dispose();
                }
            };
            panel.setOpaque(false);
            panel.setBorder(BorderFactory.createEmptyBorder(m + 24, m + 24, m + 20, m + 24));
            JLabel tl = new JLabel("<html><div style='width:" + width + "px'>" + esc(title) + "</div></html>");
            tl.setFont(font(Font.PLAIN, 24));
            tl.setForeground(TEXT);
            tl.setBorder(BorderFactory.createEmptyBorder(0, 0, 16, 0));
            content.setOpaque(false);
            buttons.setOpaque(false);
            buttons.setBorder(BorderFactory.createEmptyBorder(24, 0, 0, 0));
            panel.add(tl, BorderLayout.NORTH);
            panel.add(content, BorderLayout.CENTER);
            panel.add(buttons, BorderLayout.SOUTH);
            fixedWidth = width + 2 * m + 48;
            setLayout(null);
            add(panel);
            setOpaque(false);
            setFocusable(true);
            // modal: swallow every mouse event that reaches the overlay (outside the card)
            addMouseListener(new java.awt.event.MouseAdapter() {
            });
            addMouseMotionListener(new java.awt.event.MouseMotionAdapter() {
            });
            addMouseWheelListener(e -> {
            });
            Action esc = new AbstractAction() {
                public void actionPerformed(java.awt.event.ActionEvent e) {
                    dispose();
                }
            };
            Action enter = new AbstractAction() {
                public void actionPerformed(java.awt.event.ActionEvent e) {
                    if (defBtn != null && defBtn.isEnabled()) defBtn.doClick();
                }
            };
            for (int cond : new int[]{WHEN_FOCUSED, WHEN_ANCESTOR_OF_FOCUSED_COMPONENT}) {
                getInputMap(cond).put(KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), "qc-esc");
                getInputMap(cond).put(KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ENTER, 0), "qc-enter");
                getActionMap().put("qc-esc", esc);
                getActionMap().put("qc-enter", enter);
            }
        }

        void setDefault(JButton b) {
            defBtn = b;
        }

        Container getContentPane() {
            return panel;
        }

        void addWindowListener(java.awt.event.WindowAdapter w) {
            closers.add(w);
        }

        public void doLayout() {
            panel.setBounds((getWidth() - fixedWidth) / 2, Math.max(8, (getHeight() - panelH) / 2), fixedWidth, panelH);
        }

        public void paint(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            float e = ease(k);
            g.setColor(new Color(0, 0, 0, (int) (72 * e)));
            g.fillRect(0, 0, getWidth(), getHeight());
            if (k < 1f) {
                g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, Math.max(0f, Math.min(1f, e))));
                double sc = 0.9 + 0.1 * e;
                double cx = panel.getX() + panel.getWidth() / 2.0, cy = panel.getY() + panel.getHeight() / 2.0;
                g.translate(cx, cy);
                g.scale(sc, sc);
                g.translate(-cx, -cy);
            }
            paintChildren(g);
            g.dispose();
        }

        /** show centred in the main window with a short fade + scale; returns when the dialog is closed */
        void open(int height) {
            JLayeredPane lp = frame.getLayeredPane();
            panelH = height > 0 ? height : panel.getPreferredSize().height;
            prevFocus = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
            setBounds(0, 0, lp.getWidth(), lp.getHeight());
            lp.add(this, JLayeredPane.MODAL_LAYER);
            lp.moveToFront(this);
            lp.addComponentListener(follow);
            isOpen = true;
            k = 0f;
            doLayout();
            validate();
            final JTextComponent tf = firstText(panel);
            SwingUtilities.invokeLater(() -> {
                if (tf != null) {
                    tf.requestFocusInWindow();
                    tf.selectAll();
                } else requestFocusInWindow();
            });
            final long t0 = System.nanoTime();
            animT = new javax.swing.Timer(8, null);
            animT.addActionListener(ev -> {
                k = (float) Math.min(1.0, (System.nanoTime() - t0) / 160e6);
                repaint();
                if (k >= 1f) animT.stop();
            });
            animT.start();
            loop = Toolkit.getDefaultToolkit().getSystemEventQueue().createSecondaryLoop();
            loop.enter();
        }

        static JTextComponent firstText(Container c) {
            for (Component x : c.getComponents()) {
                if (x instanceof JTextComponent) return (JTextComponent) x;
                if (x instanceof Container) {
                    JTextComponent t = firstText((Container) x);
                    if (t != null) return t;
                }
            }
            return null;
        }

        void dispose() {
            if (!isOpen) return;
            isOpen = false;
            if (animT != null) animT.stop();
            JLayeredPane lp = frame.getLayeredPane();
            lp.removeComponentListener(follow);
            lp.remove(this);
            lp.repaint();
            if (prevFocus != null && prevFocus.isShowing()) prevFocus.requestFocusInWindow();
            for (java.awt.event.WindowAdapter w : closers) w.windowClosed(null);
            if (loop != null) loop.exit();
        }
    }

    static JLabel dlgText(String s, int w) {
        JLabel l = new JLabel("<html><div style='width:" + w + "px'>" + esc(s) + "</div></html>");
        l.setFont(font(Font.PLAIN, 14));
        l.setForeground(SUBTLE);
        return l;
    }

    /** profile settings (photo, name, theme) - same content as the phone's Settings, without the extras */
    static class ThemeSeg extends JComponent {
        final int idx;
        final String label;

        ThemeSeg(int idx, String label) {
            this.idx = idx;
            this.label = label;
            setPreferredSize(new Dimension(100, 56));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            addMouseListener(new java.awt.event.MouseAdapter() {
                public void mouseClicked(java.awt.event.MouseEvent e) {
                    setThemeMode(ThemeSeg.this.idx);
                }
            });
        }

        protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            aa(g);
            boolean sel = themeMode == idx;
            int w = getWidth(), h = getHeight(), r = sel ? 28 : h;
            g.setColor(sel ? PRIMARY : HOVER);
            g.fillRoundRect(0, 0, w, h, r, r);
            g.setColor(sel ? ONPRIM : TEXT);
            g.setFont(fontM(16));
            FontMetrics fm = g.getFontMetrics();
            g.drawString(label, (w - fm.stringWidth(label)) / 2, (h + fm.getAscent() - fm.getDescent()) / 2);
            g.dispose();
        }
    }

    static void pickProfilePhoto() {
        List<File> picked = nativePick(false, false, "Choose profile photo", "Images (*.jpg;*.jpeg;*.png;*.gif;*.bmp)|*.jpg;*.jpeg;*.png;*.gif;*.bmp");
        if (picked != null) {
            if (!picked.isEmpty()) saveMyPhoto(picked.get(0));
            return;
        }
        FileDialog fd = new FileDialog(frame, "Choose profile photo", FileDialog.LOAD);
        fd.setFilenameFilter((dir0, n) -> {
            String e = n.toLowerCase(Locale.ROOT);
            return e.endsWith(".jpg") || e.endsWith(".jpeg") || e.endsWith(".png") || e.endsWith(".gif") || e.endsWith(".bmp");
        });
        fd.setVisible(true);
        if (fd.getFile() != null) saveMyPhoto(new File(fd.getDirectory(), fd.getFile()));
    }

    static void editName() {
        QcDialog d = new QcDialog(frame, "Edit name", 312);
        JTextField f = plainField("Name");
        f.setText(myName);
        f.setBorder(BorderFactory.createEmptyBorder(14, 16, 14, 16));
        JPanel box = new JPanel(new BorderLayout()) {
            protected void paintComponent(Graphics g0) {
                Graphics2D g = (Graphics2D) g0.create();
                aa(g);
                g.setColor(HIGHEST);
                g.fillRoundRect(0, 0, getWidth(), getHeight(), 28, 28);
                g.dispose();
            }
        };
        box.setOpaque(false);
        box.add(f);
        d.content.add(box, BorderLayout.CENTER);
        PillBtn c = new PillBtn("Cancel", 0), o = new PillBtn("Save", 0);
        c.addActionListener(e -> d.dispose());
        Runnable save = () -> {
            saveMyName(f.getText());
            d.dispose();
        };
        o.addActionListener(e -> save.run());
        f.addActionListener(e -> save.run());
        d.buttons.add(c);
        d.buttons.add(o);
        d.open(0);
    }

    static void openSettings() {
        if (settingsDlg != null) return;
        QcDialog d = new QcDialog(frame, "Settings", 440);
        settingsDlg = d;
        JPanel col = new JPanel();
        col.setOpaque(false);
        col.setLayout(new BoxLayout(col, BoxLayout.Y_AXIS));

        final AvatarIcon big = new AvatarIcon(144);
        big.tonal = true;
        JPanel photoBox = new JPanel(null) {
            protected void paintComponent(Graphics g0) {
                big.photo = myPhoto;
                big.name = myName;
                big.paintIcon(this, g0, (getWidth() - 144) / 2, 0);
                Graphics2D g = (Graphics2D) g0.create();
                aa(g);
                int cx = (getWidth() + 144) / 2 - 44, cy = 144 - 44;
                g.setColor(DLG);
                g.fillOval(cx - 3, cy - 3, 50, 50);
                g.setColor(PRIMARY);
                g.fillOval(cx, cy, 44, 44);
                g.setColor(ONPRIM);
                g.setStroke(new BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                g.drawRoundRect(cx + 11, cy + 14, 22, 17, 4, 4);
                g.drawOval(cx + 17, cy + 18, 10, 10);
                g.dispose();
            }
        };
        photoBox.setOpaque(false);
        photoBox.setPreferredSize(new Dimension(100, 148));
        photoBox.setMaximumSize(new Dimension(Integer.MAX_VALUE, 148));
        photoBox.setAlignmentX(Component.CENTER_ALIGNMENT);
        photoBox.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        photoBox.setToolTipText("Change profile photo");
        photoBox.addMouseListener(new java.awt.event.MouseAdapter() {
            public void mouseClicked(java.awt.event.MouseEvent e) {
                pickProfilePhoto();
            }
        });
        col.add(photoBox);

        // name + pencil
        JPanel nameRow = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 0));
        nameRow.setOpaque(false);
        nameRow.setAlignmentX(Component.CENTER_ALIGNMENT);
        nameRow.setBorder(BorderFactory.createEmptyBorder(14, 0, 0, 0));
        JLabel nm = new JLabel() {
            public String getText() {
                return myName;
            }

            public Dimension getPreferredSize() {
                FontMetrics fm = getFontMetrics(getFont());
                return new Dimension(Math.min(280, fm.stringWidth(myName) + 4), fm.getHeight() + 4);
            }

            protected void paintComponent(Graphics g0) {
                Graphics2D g = (Graphics2D) g0.create();
                aa(g);
                g.setFont(fontFor(Font.PLAIN, 28, myName));
                g.setColor(TEXT);
                String t = myName;
                FontMetrics fm = g.getFontMetrics();
                while (t.length() > 1 && fm.stringWidth(t) > getWidth()) t = t.substring(0, t.length() - 2) + "…";
                g.drawString(t, 0, (getHeight() + fm.getAscent() - fm.getDescent()) / 2);
                g.dispose();
            }
        };
        nm.setFont(fontFor(Font.PLAIN, 28, myName));
        JComponent pen = new JComponent() {
            boolean hov;

            {
                setPreferredSize(new Dimension(36, 36));
                setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                setToolTipText("Edit name");
                addMouseListener(new java.awt.event.MouseAdapter() {
                    public void mouseClicked(java.awt.event.MouseEvent e) {
                        editName();
                    }

                    public void mouseEntered(java.awt.event.MouseEvent e) {
                        hov = true;
                        repaint();
                    }

                    public void mouseExited(java.awt.event.MouseEvent e) {
                        hov = false;
                        repaint();
                    }
                });
            }

            protected void paintComponent(Graphics g0) {
                Graphics2D g = (Graphics2D) g0.create();
                aa(g);
                g.setColor(alpha(TEXT, hov ? 40 : 22));
                g.fillOval(0, 0, 36, 36);
                g.setColor(TEXT);
                g.setStroke(new BasicStroke(1.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                g.draw(svg("M12,24.5L12.8,20.6L22.4,11A2,2 0 0 1 25.2,11L25,11.2A2,2 0 0 1 25,14L15.4,23.6Z"));
                g.dispose();
            }
        };
        nameRow.add(nm);
        nameRow.add(pen);
        col.add(nameRow);

        JLabel hint = new JLabel("Other devices will see you with this name.");
        hint.setFont(font(Font.PLAIN, 14));
        hint.setForeground(SUBTLE);
        hint.setAlignmentX(Component.CENTER_ALIGNMENT);
        hint.setBorder(BorderFactory.createEmptyBorder(4, 0, 0, 0));
        col.add(hint);

        PillBtn rm = new PillBtn("Remove photo", 0) {
            public Dimension getPreferredSize() {
                return myPhoto == null ? new Dimension(0, 0) : super.getPreferredSize();
            }

            public Dimension getMaximumSize() {
                return getPreferredSize();
            }

            protected void paintComponent(Graphics g) {
                if (myPhoto != null) super.paintComponent(g);
            }
        };
        rm.setAlignmentX(Component.CENTER_ALIGNMENT);
        rm.addActionListener(e -> {
            if (myPhoto != null) {
                removeMyPhoto();
                col.revalidate();
                col.repaint();
            }
        });
        col.add(rm);

        // theme card: System | Dark | Light
        JPanel card = new JPanel(new BorderLayout()) {
            protected void paintComponent(Graphics g0) {
                Graphics2D g = (Graphics2D) g0.create();
                aa(g);
                g.setColor(HIGHEST);
                g.fillRoundRect(0, 0, getWidth(), getHeight(), 56, 56);
                g.dispose();
            }
        };
        card.setOpaque(false);
        card.setBorder(BorderFactory.createEmptyBorder(20, 20, 20, 20));
        card.setAlignmentX(Component.CENTER_ALIGNMENT);
        JLabel tt = new JLabel("Theme");
        tt.setFont(fontM(18));
        tt.setForeground(TEXT);
        tt.setBorder(BorderFactory.createEmptyBorder(0, 4, 16, 0));
        card.add(tt, BorderLayout.NORTH);
        JPanel seg = new JPanel(new GridLayout(1, 3, 6, 0));
        seg.setOpaque(false);
        seg.add(new ThemeSeg(0, "System"));
        seg.add(new ThemeSeg(1, "Dark"));
        seg.add(new ThemeSeg(2, "Light"));
        card.add(seg, BorderLayout.CENTER);
        card.setMaximumSize(new Dimension(Integer.MAX_VALUE, 140));
        JPanel gap = new JPanel();
        gap.setOpaque(false);
        gap.setMaximumSize(new Dimension(1, 22));
        gap.setPreferredSize(new Dimension(1, 22));
        col.add(gap);
        col.add(card);

        d.content.add(col, BorderLayout.CENTER);
        PillBtn done = new PillBtn("Close", 0);
        done.addActionListener(e -> d.dispose());
        d.buttons.add(done);
        d.addWindowListener(new java.awt.event.WindowAdapter() {
            public void windowClosed(java.awt.event.WindowEvent e) {
                settingsDlg = null;
            }
        });
        d.open(0);
    }

    /** returns true when the positive button was pressed */
    static boolean confirm(String title, String msg, String ok, String cancel) {
        QcDialog d = new QcDialog(frame, title, 312);
        d.content.add(dlgText(msg, 312), BorderLayout.CENTER);
        PillBtn c = new PillBtn(cancel, 0), o = new PillBtn(ok, 0);
        c.addActionListener(e -> d.dispose());
        o.addActionListener(e -> {
            d.result = true;
            d.dispose();
        });
        d.buttons.add(c);
        d.buttons.add(o);
        d.setDefault(o);
        d.open(0);
        return d.result;
    }

    static void info(String title, String msg) {
        QcDialog d = new QcDialog(frame, title, 312);
        d.content.add(dlgText(msg, 312), BorderLayout.CENTER);
        PillBtn o = new PillBtn("OK", 0);
        o.addActionListener(e -> d.dispose());
        d.buttons.add(o);
        d.setDefault(o);
        d.open(0);
    }

    /** chat area: surface with 28 px rounded top corners on the surfaceContainer window (Google-Messages look) */
    static class RoundTop extends JPanel {
        /** top-left corner cut-out (28 px radius), built once; the right corner is this mirrored */
        static final java.awt.geom.Area CMASK;

        static {
            java.awt.geom.Area a = new java.awt.geom.Area(new Rectangle(0, 0, 28, 28));
            a.subtract(new java.awt.geom.Area(new Ellipse2D.Float(0, 0, 56, 56)));
            CMASK = a;
        }

        RoundTop() {
            super(new BorderLayout());
            setOpaque(false);
        }

        protected void paintComponent(Graphics g) {
            g.setColor(BG);                       // plain rectangle = fast path; the corners are cut by the masks below
            g.fillRect(0, 0, getWidth(), getHeight());
        }

        public void paint(Graphics g0) {
            super.paint(g0);                      // rectangular clip only: no slow shape-clipped painting of the whole chat
            Graphics2D m = (Graphics2D) g0.create();
            aa(m);
            m.setColor(SIDEBAR);
            m.fill(CMASK);
            m.translate(getWidth(), 0);
            m.scale(-1, 1);
            m.fill(CMASK);
            m.dispose();
        }
    }

    static class TrackW extends JPanel implements Scrollable {
        TrackW() {
            super(new BorderLayout());
        }

        public Dimension getPreferredScrollableViewportSize() {
            return getPreferredSize();
        }

        public int getScrollableUnitIncrement(Rectangle r, int o, int d) {
            return 18;
        }

        public int getScrollableBlockIncrement(Rectangle r, int o, int d) {
            return o == SwingConstants.VERTICAL ? r.height - 24 : r.width;
        }

        public boolean getScrollableTracksViewportWidth() {
            return true;
        }

        public boolean getScrollableTracksViewportHeight() {
            return false;
        }
    }

    /** thin M3-style scroll bar */
    static void slimScroll(JScrollPane sp) {
        for (JScrollBar sb : new JScrollBar[]{sp.getVerticalScrollBar(), sp.getHorizontalScrollBar()}) {
            sb.setOpaque(false);
            sb.setPreferredSize(sb == sp.getVerticalScrollBar() ? new Dimension(10, 10) : new Dimension(10, 10));
            sb.setUI(new javax.swing.plaf.basic.BasicScrollBarUI() {
                protected void configureScrollBarColors() {
                }

                protected JButton createDecreaseButton(int o) {
                    return zero();
                }

                protected JButton createIncreaseButton(int o) {
                    return zero();
                }

                JButton zero() {
                    JButton b = new JButton();
                    b.setPreferredSize(new Dimension(0, 0));
                    return b;
                }

                protected void paintTrack(Graphics g, JComponent c, Rectangle r) {
                }

                protected void paintThumb(Graphics g0, JComponent c, Rectangle r) {
                    if (r.isEmpty()) return;
                    Graphics2D g = (Graphics2D) g0.create();
                    aa(g);
                    g.setColor(alpha(OUTLINE, isThumbRollover() ? 150 : 90));
                    g.fillRoundRect(r.x + 2, r.y + 2, r.width - 4, r.height - 4, 8, 8);
                    g.dispose();
                }
            });
        }
    }

    static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\n", "<br>");
    }

    static int curMaxW = 380;

    static void setWrapped(JLabel l, String text, int maxW) {
        FontMetrics fm = l.getFontMetrics(l.getFont());
        int w = 0;
        for (String line : text.split("\n", -1)) w = Math.max(w, fm.stringWidth(line));
        if (w <= maxW) {
            l.setText("<html>" + esc(text) + "</html>");
        } else {
            l.setText("<html><div style='width:" + maxW + "px'>" + esc(text) + "</div></html>");
        }
    }

    /**
     * Message text: wraps to the bubble width (long words are broken too), re-wraps on resize,
     * long messages show 10 lines + "View more" / "View less" (like the phone), with a smooth open / close.
     */
    static class TextBody extends JComponent {
        static final int COLLAPSED_LINES = 10, COLLAPSE_CHARS = 1500, LINK_H = 28;
        final String text;
        final Color fg;
        int maxW;
        boolean longText, expanded, animating;
        int curH = -1, fromH, toH;
        long animT0;
        List<String> lines = new ArrayList<>();
        int builtW = -1, textW, fullLines;
        javax.swing.Timer anim;

        TextBody(String text, Font f, Color fg, int maxW) {
            this.text = text.replace("\t", "    ").replace("\r", "");
            this.fg = fg;
            this.maxW = maxW;
            setFont(f);
            setOpaque(false);
            setForeground(fg);
        }

        void setMaxW(int w) {
            if (w == maxW) return;
            maxW = w;
            curH = -1;
            revalidate();
            repaint();
        }

        private int lh() {
            return getFontMetrics(getFont()).getHeight() + 2;
        }

        /** greedy word wrap, a word wider than the line is cut by characters */
        private List<String> wrap(String src, int w, FontMetrics fm) {
            List<String> out = new ArrayList<>();
            for (String para : src.split("\n", -1)) {
                if (para.isEmpty()) {
                    out.add("");
                    continue;
                }
                StringBuilder cur = new StringBuilder();
                for (String word : para.split("(?<= )", -1)) {
                    if (fm.stringWidth(cur + word) <= w) {
                        cur.append(word);
                        continue;
                    }
                    if (cur.length() > 0) {
                        out.add(cur.toString());
                        cur.setLength(0);
                    }
                    while (fm.stringWidth(word) > w && word.length() > 1) {
                        int n = 1;
                        while (n < word.length() && fm.stringWidth(word.substring(0, n + 1)) <= w) n++;
                        out.add(word.substring(0, n));
                        word = word.substring(n);
                    }
                    cur.append(word);
                }
                out.add(cur.toString());
            }
            return out;
        }

        private void build() {
            if (builtW == maxW) return;
            builtW = maxW;
            FontMetrics fm = getFontMetrics(getFont());
            boolean huge = text.length() > COLLAPSE_CHARS;
            String src = (!expanded && huge) ? text.substring(0, COLLAPSE_CHARS) : text;
            lines = wrap(src, maxW, fm);
            fullLines = lines.size();
            longText = huge || fullLines > COLLAPSED_LINES;
            if (!expanded && huge && !lines.isEmpty()) {
                int li = lines.size() - 1;
                lines.set(li, lines.get(li) + "\u2026");
            }
            textW = 0;
            for (String l : lines) textW = Math.max(textW, fm.stringWidth(l));
        }

        /** the lines that are drawn right now (collapsed = first 10, last one with an ellipsis) */
        private List<String> shown() {
            build();
            if (expanded || animating || !longText || lines.size() <= COLLAPSED_LINES) return lines;
            List<String> l = new ArrayList<>(lines.subList(0, COLLAPSED_LINES));
            FontMetrics fm = getFontMetrics(getFont());
            String last = l.get(COLLAPSED_LINES - 1).replaceAll("\\s+$", "");
            while (last.length() > 1 && fm.stringWidth(last + "\u2026") > maxW) last = last.substring(0, last.length() - 1);
            l.set(COLLAPSED_LINES - 1, last + "\u2026");
            return l;
        }

        private int targetH() {
            build();
            int n = (expanded || !longText) ? lines.size() : Math.min(lines.size(), COLLAPSED_LINES);
            return n * lh() + (longText ? LINK_H : 0);
        }

        public Dimension getPreferredSize() {
            build();
            int th = targetH();
            if (curH < 0 || !animating) curH = th;
            int w = Math.min(maxW, Math.max(textW, longText ? getFontMetrics(getFont().deriveFont(Font.BOLD, 14f)).stringWidth("View more") : 0)) + 1;
            return new Dimension(w, curH);
        }

        public Dimension getMaximumSize() {
            return getPreferredSize();
        }

        public Dimension getMinimumSize() {
            return getPreferredSize();
        }

        /** is this point (in my coordinates) on the "View more / View less" link? */
        boolean linkHit(Point p) {
            if (!longText) return false;
            int y0 = curH - LINK_H;
            FontMetrics fm = getFontMetrics(getFont().deriveFont(Font.BOLD, 14f));
            return p.y >= y0 && p.y <= curH && p.x <= fm.stringWidth(expanded ? "View less" : "View more") + 12;
        }

        void toggle() {
            build();
            int from = getHeight() > 0 ? getHeight() : curH;
            expanded = !expanded;
            builtW = -1;
            build();
            int to = targetH();
            if (anim != null) anim.stop();
            fromH = from;
            toH = to;
            animating = true;
            animT0 = System.nanoTime();
            anim = new javax.swing.Timer(15, e -> {
                float t = Math.min(1f, (System.nanoTime() - animT0) / 220e6f);
                curH = fromH + Math.round((toH - fromH) * ease(t));
                if (t >= 1f) {
                    animating = false;
                    curH = toH;
                    anim.stop();
                }
                revalidate();
                Container c = getParent();
                while (c != null && c != chatBox) c = c.getParent();
                if (c != null) c.revalidate();
                repaint();
            });
            anim.start();
        }

        protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            aa(g);
            g.clipRect(0, 0, getWidth(), getHeight());
            g.setFont(getFont());
            g.setColor(getForeground());
            FontMetrics fm = g.getFontMetrics();
            int lh = lh();
            List<String> sh = shown();
            int y = fm.getAscent() + 1;
            for (String l : sh) {
                g.drawString(l, 0, y);
                y += lh;
            }
            if (longText) {
                g.setFont(getFont().deriveFont(Font.BOLD, 14f));
                g.setColor(PRIMARY);
                int ly = Math.min(y + 4 + g.getFontMetrics().getAscent() - 2, getHeight() - 6);
                g.drawString(expanded ? "View less" : "View more", 0, ly);
            }
            g.dispose();
        }
    }

    static JLabel wrapLabel(String text, Font f, Color c, int maxW) {
        JLabel l = new JLabel();
        l.setFont(f);
        l.setForeground(c);
        setWrapped(l, text, maxW);
        return l;
    }

    /** re-wrap every text bubble when the window gets wider / narrower */
    static void rewrapAll() {
        int w = Math.max(220, Math.min(680, (int) (chatScroll.getViewport().getWidth() * 0.64)));
        if (Math.abs(w - curMaxW) < 24) return;
        curMaxW = w;
        for (Component row : chatBox.getComponents()) {
            if (row instanceof JPanel && ((JPanel) row).getComponentCount() > 0
                    && ((JPanel) row).getComponent(0) instanceof Bubble) {
                Bubble b = (Bubble) ((JPanel) row).getComponent(0);
                if (b.body != null) b.body.setMaxW(w);
            }
        }
        chatBox.revalidate();
        chatBox.repaint();
    }

    static void addRow(Bubble b) {
        JPanel row = new JPanel(new BorderLayout()) {
            protected void paintComponent(Graphics g0) {
                float sp = ease(selP);
                if (sp <= 0f) return;
                Graphics2D g = (Graphics2D) g0.create();
                aa(g);
                float kk = ease(b.selK);
                if (kk > 0f) {
                    g.setColor(alpha(PRIMARY, (int) (34 * kk)));
                    g.fillRect(0, 0, getWidth(), getHeight());
                }
                int d = 22, x = 12, y = (getHeight() - d) / 2 + 3;
                if (kk < 1f) {
                    g.setColor(alpha(OUTLINE, (int) (255 * sp * (1f - kk))));
                    g.setStroke(new BasicStroke(2f));
                    g.drawOval(x + 1, y + 1, d - 2, d - 2);
                }
                if (kk > 0f) {
                    float dd = d * kk;
                    g.setColor(PRIMARY);
                    g.fill(new Ellipse2D.Float(x + (d - dd) / 2f, y + (d - dd) / 2f, dd, dd));
                    if (kk > 0.35f) ic(g, IC_CHECK, x + d / 2.0, y + d / 2.0, 16 * kk, ONPRIM);
                }
                g.dispose();
            }
        };
        row.setOpaque(false);
        row.putClientProperty("b", b);
        String day = new java.text.SimpleDateFormat("EEE, d MMM").format(new Date());
        if (!day.equals(lastDay)) {
            lastDay = day;
            addDayNow(day);
        }
        Bubble prev = null;
        if (chatBox.getComponentCount() > 0) {
            Component last = chatBox.getComponent(chatBox.getComponentCount() - 1);
            if (last instanceof JPanel && ((JPanel) last).getComponentCount() > 0 && ((JPanel) last).getComponent(0) instanceof Bubble)
                prev = (Bubble) ((JPanel) last).getComponent(0);
        }
        boolean join = prev != null && prev.mine == b.mine && Math.abs(b.ms - prev.ms) < 5 * 60000L;
        b.joinPrev = join;
        if (join) {
            prev.joinNext = true;
            prev.repaint();
        }
        row.putClientProperty("top", join ? 2 : 8);
        row.setBorder(BorderFactory.createEmptyBorder(join ? 2 : 8, 12 + Math.round(32 * ease(selP)), 0, 12));
        row.addMouseListener(new java.awt.event.MouseAdapter() {      // whole row / circle selects too
            public void mouseClicked(java.awt.event.MouseEvent e) {
                if (SwingUtilities.isLeftMouseButton(e) && selMode()) toggleSel(b);
            }
        });
        row.add(b, b.mine ? BorderLayout.EAST : BorderLayout.WEST);
        b.row = row;
        if (!b.skipAnim) b.startAnim();
        b.addMouseListener(new java.awt.event.MouseAdapter() {
            public void mousePressed(java.awt.event.MouseEvent e) {
                popup(e);
            }

            public void mouseReleased(java.awt.event.MouseEvent e) {
                popup(e);
            }

            public void mouseClicked(java.awt.event.MouseEvent e) {      // tap = time + tick slide open (text messages)
                if (!SwingUtilities.isLeftMouseButton(e)) return;
                if (selMode()) {
                    toggleSel(b);
                    return;
                }
                if (b.mediaClick(e)) return;
                if (b.body != null && b.body.linkHit(SwingUtilities.convertPoint(b, e.getPoint(), b.body))) {
                    b.body.toggle();
                    return;
                }
                if (b.pb == null) b.strip.set(b.strip.k < 0.5f, true);
            }

            public void mouseExited(java.awt.event.MouseEvent e) {
                b.setCursor(Cursor.getDefaultCursor());
            }

            void popup(java.awt.event.MouseEvent e) {      // right click = selection mode (like the phone's long press)
                if (!e.isPopupTrigger()) return;
                toggleSel(b);
            }
        });
        b.addMouseMotionListener(new java.awt.event.MouseMotionAdapter() {
            public void mouseMoved(java.awt.event.MouseEvent e) {
                boolean hand = !selMode() && b.body != null
                        && b.body.linkHit(SwingUtilities.convertPoint(b, e.getPoint(), b.body));
                b.setCursor(hand ? Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) : Cursor.getDefaultCursor());
            }
        });
        emptyHint.setVisible(false);
        chatBox.add(row);
        chatBox.revalidate();
        scrollToEnd();
    }

    // ---------------- selection mode (right click on a message)
    static final LinkedHashSet<Bubble> selSet = new LinkedHashSet<>();
    static JLabel selCount;
    static JPanel headerCards;
    static CircleBtn selFolder, selLink;

    static boolean selMode() {
        return !selSet.isEmpty();
    }

    static void toggleSel(Bubble b) {
        List<Bubble> grp = b.cluster != null ? b.cluster : Collections.singletonList(b);
        boolean add = !selSet.contains(b);
        for (Bubble x : grp) {
            if (add) selSet.add(x);
            else selSet.remove(x);
            x.sel = add;
        }
        updateSelUi();
    }

    static void clearSel() {
        if (selSet.isEmpty()) return;
        for (Bubble b : selSet) b.sel = false;
        selSet.clear();
        updateSelUi();
    }

    static List<Bubble> selInOrder() {
        List<Bubble> l = new ArrayList<>();
        for (Component c : chatBox.getComponents()) {
            if (c instanceof JComponent) {
                Object o = ((JComponent) c).getClientProperty("b");
                if (o instanceof Bubble && selSet.contains(o)) l.add((Bubble) o);
            }
        }
        return l;
    }

    static float selP = 0f;
    static javax.swing.Timer selTimer;
    static Fader fader;

    static float ease(float v) {
        v = Math.max(0f, Math.min(1f, v));
        return v * v * (3 - 2 * v);
    }

    /** crossfade between the normal header and the selection bar (soft slide) */
    static class Fader extends JPanel {
        final JComponent a, b;
        float p;

        Fader(JComponent a, JComponent b) {
            super(null);
            this.a = a;
            this.b = b;
            setOpaque(false);
            add(a);
            add(b);
            b.setVisible(false);
        }

        public void doLayout() {
            a.setBounds(0, 0, getWidth(), getHeight());
            b.setBounds(0, 0, getWidth(), getHeight());
        }

        public Dimension getPreferredSize() {
            Dimension d = a.getPreferredSize(), e = b.getPreferredSize();
            return new Dimension(Math.max(d.width, e.width), Math.max(d.height, e.height));
        }

        void setP(float v) {
            boolean wasMid = p > 0f && p < 1f;
            p = v;
            boolean av = v < 1f, bv = v > 0f;
            if (a.isVisible() != av || b.isVisible() != bv) {
                a.setVisible(av);
                b.setVisible(bv);
                revalidate();
            }
            repaint();
        }

        protected void paintChildren(Graphics g0) {
            if (p <= 0f || p >= 1f || getWidth() <= 0) {
                super.paintChildren(g0);
                return;
            }
            float e = ease(p);
            JComponent[] cs = {a, b};
            for (int i = 0; i < 2; i++) {
                JComponent c = cs[i];
                c.validate();
                java.awt.image.BufferedImage im = new java.awt.image.BufferedImage(getWidth(), getHeight(),
                        java.awt.image.BufferedImage.TYPE_INT_ARGB);
                Graphics2D ig = im.createGraphics();
                c.paint(ig);
                ig.dispose();
                Graphics2D g = (Graphics2D) g0.create();
                g.setComposite(AlphaComposite.SrcOver.derive(i == 0 ? 1f - e : e));
                g.drawImage(im, 0, i == 0 ? Math.round(-8 * e) : Math.round(8 * (1f - e)), null);
                g.dispose();
            }
        }
    }

    static void updateSelUi() {
        boolean on = selMode();
        if (selCount != null && on) selCount.setText(selSet.size() + " selected");
        if (selFolder != null) {
            Bubble one = selSet.size() == 1 ? selSet.iterator().next() : null;
            selFolder.setVisible(one != null && one.saved != null);
            selLink.setVisible(one != null && one.saved == null && firstUrl(one.text) != null);
        }
        if (selTimer != null && selTimer.isRunning()) return;
        selTimer = new javax.swing.Timer(15, e -> {
            boolean busy = false;
            float tgt = selMode() ? 1f : 0f;
            boolean pChanged = false;
            if (selP != tgt) {
                selP += Math.signum(tgt - selP) * 0.09f;
                if (Math.abs(tgt - selP) < 0.09f) selP = tgt;
                pChanged = true;
                busy = true;
            }
            int left = 12 + Math.round(32 * ease(selP));
            for (Component c : chatBox.getComponents()) {
                if (!(c instanceof JComponent)) continue;
                JComponent jc = (JComponent) c;
                Object o = jc.getClientProperty("b");
                if (!(o instanceof Bubble)) continue;
                Bubble bb = (Bubble) o;
                float t = bb.sel ? 1f : 0f;
                if (bb.selK != t) {
                    bb.selK += Math.signum(t - bb.selK) * 0.14f;
                    if (Math.abs(t - bb.selK) < 0.14f) bb.selK = t;
                    busy = true;
                    jc.repaint();
                }
                if (pChanged) {
                    int top = (Integer) jc.getClientProperty("top");
                    jc.setBorder(BorderFactory.createEmptyBorder(top, left, 0, 12));
                }
            }
            if (pChanged) {
                float p = selP;
                if (fader != null) fader.setP(p);
                float k1 = ease(p), k2 = ease((p - 0.2f) / 0.8f), k3 = ease((p - 0.35f) / 0.65f);
                if (selClose != null) {
                    selClose.k = k1;
                    selFolder.k = k2;
                    selLink.k = k2;
                    selCopy.k = k2;
                    selDel.k = k3;
                }
                chatBox.revalidate();
                chatBox.repaint();
            }
            if (!busy) selTimer.stop();
        });
        selTimer.start();
    }

    static CircleBtn selClose, selCopy, selDel;

    static String firstUrl(String t) {
        java.util.regex.Matcher um = java.util.regex.Pattern.compile("https?://\\S+").matcher(t == null ? "" : t);
        return um.find() ? um.group() : null;
    }

    static void deleteSelected() {
        List<Bubble> l = selInOrder();
        if (l.isEmpty()) return;
        if (!confirm(l.size() == 1 ? "Delete message?" : "Delete " + l.size() + " messages?", "Removed from this PC only. Received files are also deleted from storage.", "Delete", "Cancel"))
            return;
        clearSel();
        for (Bubble b : l) deleteBubble(b);
        rebuildClusters();
    }

    static void copySelected() {
        StringBuilder sb = new StringBuilder();
        for (Bubble b : selInOrder()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(b.text);
        }
        Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new java.awt.datatransfer.StringSelection(sb.toString()), null);
        clearSel();
    }

    static void clearChat() {
        clearSel();
        try {
            if (!peerId.isEmpty()) Files.deleteIfExists(histFile(peerId).toPath());
        } catch (Exception ignored) {
        }
        lastDay = "";
        for (Component c : chatBox.getComponents()) if (c != emptyHint) chatBox.remove(c);
        byUid.clear();
        emptyHint.setVisible(true);
        chatBox.revalidate();
        chatBox.repaint();
    }

    /** recursively delete a file or folder */
    static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.isDirectory() ? f.listFiles() : null;
        if (kids != null) for (File k : kids) deleteRecursive(k);
        f.delete();
    }

    /** true only for things QuickChat itself saved (inside saveDir) - never touch the user's own originals */
    static boolean insideSaveDir(File f) {
        try {
            String root = saveDir.getCanonicalPath() + File.separator;
            return f.getCanonicalPath().startsWith(root);
        } catch (Exception e) {
            return false;
        }
    }

    /** remove one entry from this peer's saved chat log so it does not come back after restart */
    static void histRemove(Bubble b) {
        if (peerId.isEmpty()) return;
        try {
            File hf = histFile(peerId);
            if (!hf.exists()) return;
            List<String> lines = new ArrayList<>(Files.readAllLines(hf.toPath(), StandardCharsets.UTF_8));
            boolean isFile = b.saved != null || b.tile != null;
            String kind = isFile ? "F" : "T";
            String path = b.saved != null ? b.saved.getAbsolutePath() : null;
            for (int i = lines.size() - 1; i >= 0; i--) {
                String[] p = lines.get(i).split("\t", -1);
                if (p.length < 5 || !p[0].equals(kind) || !p[1].equals(b.mine ? "1" : "0")) continue;
                if (!hUnesc(p[3]).equals(b.text)) continue;
                if (path != null && !hUnesc(p[4]).equals(path)) continue;
                lines.remove(i);
                break;
            }
            Files.write(hf.toPath(), (String.join("\n", lines) + (lines.isEmpty() ? "" : "\n")).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    static void deleteBubble(Bubble b) {
        // received files/folders: delete from storage too (sent originals are never touched)
        if (!b.mine && b.saved != null && insideSaveDir(b.saved)) deleteRecursive(b.saved);
        histRemove(b);
        if (b.row != null) chatBox.remove(b.row);
        if (b.uid != null) byUid.remove(b.uid);
        chatBox.revalidate();
        chatBox.repaint();
    }

    static javax.swing.Timer scrollTimer;

    static void scrollToEnd() {
        SwingUtilities.invokeLater(() -> {
            JScrollBar sb = chatScroll.getVerticalScrollBar();
            if (scrollTimer != null) scrollTimer.stop();
            scrollTimer = new javax.swing.Timer(12, null);
            scrollTimer.addActionListener(e -> {
                int target = sb.getMaximum() - sb.getVisibleAmount();
                int diff = target - sb.getValue();
                if (Math.abs(diff) <= 2) {
                    sb.setValue(target);
                    scrollTimer.stop();
                } else {
                    sb.setValue(sb.getValue() + (diff > 0 ? Math.max(1, diff / 4) : Math.min(-1, diff / 4)));
                }
            });
            scrollTimer.start();
        });
    }

    static Bubble addTextBubble(boolean mine, String text, String uid, String quote) {
        Bubble b = new Bubble(mine);
        b.uid = uid;
        b.text = text;
        if (LOADING.get()) {
            b.skipAnim = true;
            b.setTime(FORCE_T.get());
        }
        histAdd("T", mine, text, "");
        final Color fg = mine ? ONPCONT : TEXT;
        JPanel col = new JPanel();
        col.setOpaque(false);
        col.setLayout(new BoxLayout(col, BoxLayout.Y_AXIS));
        if (quote != null && !quote.isEmpty()) {          // reply quote: soft rounded box in the bubble
            JPanel q = new JPanel(new BorderLayout()) {
                protected void paintComponent(Graphics g0) {
                    Graphics2D g = (Graphics2D) g0.create();
                    aa(g);
                    g.setColor(alpha(fg, 28));
                    g.fillRoundRect(0, 0, getWidth(), getHeight(), 14, 14);
                    g.dispose();
                }
            };
            q.setOpaque(false);
            q.setBorder(BorderFactory.createEmptyBorder(6, 10, 6, 10));
            JLabel ql = wrapLabel(quote.length() > 120 ? quote.substring(0, 120) + "..." : quote,
                    sysFont(Font.PLAIN, 13), alpha(fg, 220), 300);
            q.add(ql, BorderLayout.CENTER);
            q.setAlignmentX(Component.LEFT_ALIGNMENT);
            col.add(q);
            col.add(Box.createVerticalStrut(6));
        }
        TextBody l = new TextBody(text, sysFont(Font.PLAIN, 16), fg, curMaxW);
        b.body = l;
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        col.add(l);
        b.add(col, BorderLayout.CENTER);
        if (uid != null && !uid.isEmpty()) byUid.put(uid, b);
        SwingUtilities.invokeLater(() -> addRow(b));
        return b;
    }

    static String humanSize(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format("%.0f KB", n / 1024.0);
        if (n < 1024L * 1024 * 1024) return String.format("%.1f MB", n / 1048576.0);
        return String.format("%.2f GB", n / 1073741824.0);
    }

    static Bubble addFileBubble(boolean mine, String name, long size) {
        Bubble b = new Bubble(mine);
        b.text = name;
        if (LOADING.get()) {
            b.skipAnim = true;
            b.setTime(FORCE_T.get());
        }
        final Color fg = mine ? ONPCONT : TEXT;
        b.card.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 16));
        JPanel top = new JPanel(new BorderLayout(14, 0));
        top.setOpaque(false);
        b.tile = new FileTile(name, 56);
        b.tile.pct = 0;
        top.add(b.tile, BorderLayout.WEST);
        JPanel txt = new JPanel();
        txt.setOpaque(false);
        txt.setLayout(new BoxLayout(txt, BoxLayout.Y_AXIS));
        String disp = name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
        String shown = disp.length() > 34 ? disp.substring(0, 31) + "..." : disp;
        JLabel n = new JLabel(shown);
        n.setFont(fontFor(Font.BOLD, 15, shown));
        n.setForeground(fg);
        b.fileSizeText = name.endsWith("/") && size <= 0 ? "Folder" : humanSize(size);
        b.fileSub = new JLabel(b.fileSizeText);
        b.fileSub.setFont(sysFont(Font.PLAIN, 13));
        b.fileSub.setForeground(alpha(fg, 200));
        txt.add(Box.createVerticalGlue());
        txt.add(n);
        txt.add(Box.createVerticalStrut(3));
        txt.add(b.fileSub);
        txt.add(Box.createVerticalGlue());
        top.add(txt, BorderLayout.CENTER);
        JPanel col = new JPanel(new BorderLayout(0, 8));
        col.setOpaque(false);
        col.add(top, BorderLayout.CENTER);
        b.pb = new Bar();
        b.pb.fill = PRIMARY;
        b.pb.track = alpha(fg, 40);
        b.pb.setPreferredSize(new Dimension(236, 4));
        col.add(b.pb, BorderLayout.SOUTH);
        b.add(col, BorderLayout.CENTER);
        b.strip.set(true, false);
        b.addMouseListener(new java.awt.event.MouseAdapter() {
            public void mouseClicked(java.awt.event.MouseEvent e) {
                if (b.saved != null && b.mtile == null && SwingUtilities.isLeftMouseButton(e) && !selMode()) {   // pictures / videos open in the viewer instead
                    try {
                        Desktop.getDesktop().open(b.saved);
                    } catch (Exception ex) {
                        addSystem("Open failed: " + ex.getMessage());
                    }
                } else if (b.saved == null && b.onCancel != null && !b.failed
                        && SwingUtilities.isLeftMouseButton(e) && !selMode()) {
                    if (confirm("Cancel transfer?", b.text, "Cancel transfer", "Keep going")) {
                        Runnable r = b.onCancel;
                        if (r != null) r.run();
                    }
                }
            }
        });
        SwingUtilities.invokeLater(() -> addRow(b));
        return b;
    }

    /** day header (plain label like the phone) */
    static void addDayNow(String s) {
        JLabel l = new JLabel(s, SwingConstants.CENTER);
        l.setFont(fontM(12));
        l.setForeground(SUBTLE);
        l.setBorder(BorderFactory.createEmptyBorder(16, 0, 4, 0));
        JPanel row = new JPanel(new BorderLayout());
        row.setOpaque(false);
        row.add(l, BorderLayout.CENTER);
        emptyHint.setVisible(false);
        chatBox.add(row);
        chatBox.revalidate();
        scrollToEnd();
    }

    /** small centred pill (connection events etc.), secondaryContainer */
    static void addSystem(String s) {
        SwingUtilities.invokeLater(() -> addSystemNow(s));
    }

    static String lastDay = "";

    static void addSystemNow(String s) {
        JLabel l = new JLabel(s.length() > 64 ? "<html><div style='text-align:center;width:420px'>" + esc(s) + "</div></html>" : s, SwingConstants.CENTER) {
            protected void paintComponent(Graphics g0) {
                Graphics2D g = (Graphics2D) g0.create();
                aa(g);
                g.setColor(HOVER);
                int rr = Math.min(getHeight(), 28);
                g.fillRoundRect(0, 0, getWidth(), getHeight(), rr, rr);
                g.dispose();
                super.paintComponent(g0);
            }
        };
        l.setFont(fontM(12));
        l.setForeground(TEXT);
        l.setBorder(BorderFactory.createEmptyBorder(5, 14, 5, 14));
        JPanel row = new JPanel(new FlowLayout(FlowLayout.CENTER, 0, 8));
        row.setOpaque(false);
        row.add(l);
        emptyHint.setVisible(false);
        chatBox.add(row);
        chatBox.revalidate();
        scrollToEnd();
    }

    /** outlined text field (M3 outlined: 4 px corners, 1 px outline, 2 px primary when focused) */
    static JTextField roundField(String hint) {
        JTextField f = new JTextField() {
            protected void paintComponent(Graphics g0) {
                Graphics2D g = (Graphics2D) g0.create();
                aa(g);
                boolean foc = isFocusOwner();
                g.setColor(foc ? PRIMARY : OUTLINE);
                g.setStroke(new BasicStroke(foc ? 2f : 1f));
                g.draw(new RoundRectangle2D.Float(1, 1, getWidth() - 2, getHeight() - 2, 8, 8));
                g.dispose();
                super.paintComponent(g0);
                if (getText().isEmpty() && !foc) {
                    g0.setColor(SUBTLE);
                    g0.setFont(getFont());
                    g0.drawString(hint, getInsets().left, (getHeight() + g0.getFontMetrics().getAscent() - g0.getFontMetrics().getDescent()) / 2);
                }
            }
        };
        f.setOpaque(false);
        f.setForeground(TEXT);
        f.setCaretColor(PRIMARY);
        f.setFont(font(Font.PLAIN, 15));
        f.setBorder(BorderFactory.createEmptyBorder(13, 16, 13, 16));
        f.addFocusListener(new java.awt.event.FocusAdapter() {
            public void focusGained(java.awt.event.FocusEvent e) {
                f.repaint();
            }

            public void focusLost(java.awt.event.FocusEvent e) {
                f.repaint();
            }
        });
        return f;
    }

    /** borderless field for the message pill */
    static void styleInput() {
        input.setSelectionColor(PCONT);
        input.setSelectedTextColor(ONPCONT);
        input.setDisabledTextColor(SUBTLE);
        input.setCaretColor(PRIMARY);
    }

    /** the message box: wraps, grows up to 5 lines, Enter = send, Shift+Enter = new line, round caret, M3 selection */
    static JTextArea msgArea(String hint) {
        JTextArea a = new JTextArea() {
            protected void paintComponent(Graphics g0) {
                super.paintComponent(g0);
                if (getDocument().getLength() == 0) {
                    Graphics2D g = (Graphics2D) g0.create();
                    aa(g);
                    g.setColor(SUBTLE);
                    g.setFont(getFont());
                    Insets in = getInsets();
                    g.drawString(hint, in.left, in.top + g.getFontMetrics().getAscent());
                    g.dispose();
                }
            }
        };
        a.setOpaque(false);
        a.setLineWrap(true);
        a.setWrapStyleWord(true);
        a.setForeground(TEXT);
        a.setFont(sysFont(Font.PLAIN, 16));
        a.setBorder(BorderFactory.createEmptyBorder(16, 4, 16, 14));
        a.setCursor(Cursor.getPredefinedCursor(Cursor.TEXT_CURSOR));
        javax.swing.text.DefaultCaret c = new javax.swing.text.DefaultCaret() {
            protected synchronized void damage(Rectangle r) {
                if (r == null) return;
                x = r.x - 2;
                y = r.y;
                width = 6;
                height = r.height;
                repaint();
            }

            public void paint(Graphics g0) {
                if (!isVisible()) return;
                try {
                    Rectangle r = getComponent().modelToView2D(getDot()).getBounds();
                    Graphics2D g = (Graphics2D) g0.create();
                    aa(g);
                    g.setColor(PRIMARY);
                    g.fillRoundRect(r.x, r.y + 1, 2, Math.max(8, r.height - 2), 2, 2);
                    g.dispose();
                } catch (Exception ignored) {
                }
            }
        };
        c.setBlinkRate(530);
        a.setCaret(c);
        return a;
    }

    static JTextField plainField(String hint) {
        JTextField f = new JTextField() {
            protected void paintComponent(Graphics g0) {
                super.paintComponent(g0);
                if (getText().isEmpty()) {
                    Graphics2D g = (Graphics2D) g0.create();
                    aa(g);
                    g.setColor(SUBTLE);
                    g.setFont(getFont());
                    g.drawString(hint, getInsets().left, (getHeight() + g.getFontMetrics().getAscent() - g.getFontMetrics().getDescent()) / 2);
                    g.dispose();
                }
            }
        };
        f.setOpaque(false);
        f.setForeground(TEXT);
        f.setCaretColor(PRIMARY);
        f.setFont(sysFont(Font.PLAIN, 16));
        f.setBorder(BorderFactory.createEmptyBorder(16, 2, 16, 2));
        return f;
    }


    // ================================================================ chat list search bar, sidebar splitter, header profile button
    static String chatFilter = "";
    static SearchBar searchBar;

    /** M3 search bar: fully rounded pill (surfaceContainerHighest), search icon, clear button, focus ring */
    static class SearchBar extends JPanel {
        final JTextField tf;
        final JComponent clear;

        SearchBar() {
            super(new BorderLayout());
            setOpaque(false);
            setPreferredSize(new Dimension(100, 48));
            setBorder(BorderFactory.createEmptyBorder(0, 50, 0, 0));
            tf = new JTextField() {
                protected void paintComponent(Graphics g0) {
                    setForeground(TEXT);
                    setCaretColor(TEXT);
                    setSelectionColor(alpha(PRIMARY, 90));
                    setSelectedTextColor(TEXT);
                    super.paintComponent(g0);
                    if (getText().isEmpty()) {
                        Graphics2D g = (Graphics2D) g0.create();
                        aa(g);
                        g.setFont(getFont());
                        g.setColor(SUBTLE);
                        FontMetrics fm = g.getFontMetrics();
                        g.drawString("Search chats", getInsets().left, (getHeight() + fm.getAscent() - fm.getDescent()) / 2);
                        g.dispose();
                    }
                }
            };
            tf.setOpaque(false);
            tf.setBorder(null);
            tf.setFont(sysFont(Font.PLAIN, 15));
            tf.setForeground(TEXT);
            tf.getCaret().setBlinkRate(530);
            add(tf, BorderLayout.CENTER);
            clear = new JComponent() {
                final StateLayer sl = new StateLayer(this);

                {
                    setPreferredSize(new Dimension(44, 48));
                    setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                    setToolTipText("Clear");
                    addMouseListener(new java.awt.event.MouseAdapter() {
                        public void mouseClicked(java.awt.event.MouseEvent e) {
                            tf.setText("");
                            tf.requestFocusInWindow();
                        }
                    });
                }

                protected void paintComponent(Graphics g0) {
                    Graphics2D g = (Graphics2D) g0.create();
                    aa(g);
                    double cx = getWidth() / 2.0, cy = getHeight() / 2.0;
                    sl.paint(g, new Ellipse2D.Double(cx - 16, cy - 16, 32, 32), TEXT);
                    ic(g, MI_CLOSE, cx, cy, 20, SUBTLE);
                    g.dispose();
                }
            };
            clear.setVisible(false);
            add(clear, BorderLayout.EAST);
            tf.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
                void ch() {
                    clear.setVisible(!tf.getText().isEmpty());
                    chatFilter = tf.getText().trim();
                    fillModel();
                    revalidate();
                    repaint();
                }

                public void insertUpdate(javax.swing.event.DocumentEvent e) {
                    ch();
                }

                public void removeUpdate(javax.swing.event.DocumentEvent e) {
                    ch();
                }

                public void changedUpdate(javax.swing.event.DocumentEvent e) {
                    ch();
                }
            });
            tf.addFocusListener(new java.awt.event.FocusAdapter() {
                public void focusGained(java.awt.event.FocusEvent e) {
                    repaint();
                }

                public void focusLost(java.awt.event.FocusEvent e) {
                    tf.getCaret().setVisible(false);
                    repaint();
                }
            });
            tf.getInputMap().put(KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), "qc-search-esc");
            tf.getActionMap().put("qc-search-esc", new AbstractAction() {
                public void actionPerformed(java.awt.event.ActionEvent e) {
                    if (!tf.getText().isEmpty()) tf.setText("");
                    else frame.getRootPane().requestFocusInWindow();
                }
            });
            tf.getInputMap().put(KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ENTER, 0), "qc-search-go");
            tf.getActionMap().put("qc-search-go", new AbstractAction() {
                public void actionPerformed(java.awt.event.ActionEvent e) {
                    if (listModel.size() > 0) openChat(listModel.get(0), false);
                }
            });
            addMouseListener(new java.awt.event.MouseAdapter() {      // click on the icon / the pill focuses the text
                public void mousePressed(java.awt.event.MouseEvent e) {
                    tf.requestFocusInWindow();
                }
            });
        }

        boolean focused() {
            return tf.hasFocus();
        }

        protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            aa(g);
            int w = getWidth(), h = getHeight();
            g.setColor(HIGHEST);
            g.fillRoundRect(0, 0, w, h, h, h);                    // radius >= half the height = fully rounded ends
            if (focused()) {
                g.setColor(PRIMARY);
                g.setStroke(new BasicStroke(2f));
                g.drawRoundRect(1, 1, w - 3, h - 3, h - 2, h - 2);
            }
            ic(g, MI_SEARCH, 25, h / 2.0, 24, focused() ? PRIMARY : SUBTLE);
            g.dispose();
        }
    }

    // ---- resizable sidebar
    static int sideW = 270;
    static final int SIDE_MIN = 240, SIDE_DEF = 270;
    static JComponent sideSplit;

    static File sideFile() {
        return new File(profDir(), "sidebar.txt");
    }

    static void loadSideW() {
        try {
            int v = Integer.parseInt(new String(Files.readAllBytes(sideFile().toPath()), StandardCharsets.UTF_8).trim());
            sideW = Math.max(SIDE_MIN, Math.min(520, v));
        } catch (Exception ignored) {
        }
    }

    static void saveSideW() {
        try {
            profDir().mkdirs();
            Files.write(sideFile().toPath(), String.valueOf(sideW).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    static int sideMax() {
        return Math.max(SIDE_MIN, Math.min(520, frame.getWidth() - 420));
    }

    static void applySideW(int w) {
        w = Math.max(SIDE_MIN, Math.min(sideMax(), w));
        if (w == sideW && sideHost.getWidth() == w) return;
        sideW = w;
        sideHost.setPreferredSize(new Dimension(w, 100));
        sideHost.invalidate();
        Container par = sideHost.getParent();
        if (par != null) {
            par.validate();
            par.repaint();
        }
        rewrapAll();
    }

    /** drag handle on the right edge of the sidebar: drag = resize, double click = default width */
    static class SideSplit extends JComponent {
        boolean hov, drag;

        SideSplit() {
            setCursor(Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR));
            setToolTipText("Drag to resize");
            java.awt.event.MouseAdapter ma = new java.awt.event.MouseAdapter() {
                public void mouseEntered(java.awt.event.MouseEvent e) {
                    hov = true;
                    repaint();
                }

                public void mouseExited(java.awt.event.MouseEvent e) {
                    hov = false;
                    repaint();
                }

                public void mousePressed(java.awt.event.MouseEvent e) {
                    drag = SwingUtilities.isLeftMouseButton(e) && !sideAnimating;
                    repaint();
                }

                public void mouseDragged(java.awt.event.MouseEvent e) {
                    if (!drag) return;
                    Point p = SwingUtilities.convertPoint(SideSplit.this, e.getPoint(), sideHost.getParent());
                    applySideW(p.x + 4);
                }

                public void mouseReleased(java.awt.event.MouseEvent e) {
                    if (drag) saveSideW();
                    drag = false;
                    repaint();
                }

                public void mouseClicked(java.awt.event.MouseEvent e) {
                    if (e.getClickCount() == 2) {
                        applySideW(SIDE_DEF);
                        saveSideW();
                    }
                }
            };
            addMouseListener(ma);
            addMouseMotionListener(ma);
        }

        protected void paintComponent(Graphics g0) {
            if (!hov && !drag) return;
            Graphics2D g = (Graphics2D) g0.create();
            aa(g);
            int h = Math.min(56, getHeight() - 16), x = getWidth() - 7;
            g.setColor(alpha(drag ? PRIMARY : OUTLINE, drag ? 210 : 150));
            g.fillRoundRect(x, (getHeight() - h) / 2, 4, h, 4, 4);
            g.dispose();
        }
    }

    /** avatar + name + status of the open chat as one tappable pill (opens the shared media screen) */
    static class HeaderProfile extends JPanel {
        final StateLayer sl;

        HeaderProfile(JComponent avatar, JComponent text, Runnable click) {
            super(new BorderLayout(10, 0));
            setOpaque(false);
            setBorder(BorderFactory.createEmptyBorder(0, 6, 0, 20));
            add(avatar, BorderLayout.WEST);
            add(text, BorderLayout.CENTER);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setToolTipText("Shared media");
            sl = new StateLayer(this);
            addMouseListener(new java.awt.event.MouseAdapter() {
                public void mouseClicked(java.awt.event.MouseEvent e) {
                    if (SwingUtilities.isLeftMouseButton(e)) click.run();
                }
            });
        }

        protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            int h = getHeight() - 8;
            sl.paint(g, new RoundRectangle2D.Float(0, 4, getWidth(), h, h, h), TEXT);
            g.dispose();
        }
    }

    /** sidebar avatar button: round state layer behind the profile picture */
    static class AvatarBtn extends JLabel {
        final StateLayer sl;

        AvatarBtn(Icon ic) {
            super(ic);
            sl = new StateLayer(this);
        }

        protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            int d = Math.min(getWidth(), getHeight());
            sl.paint(g, new Ellipse2D.Double((getWidth() - d) / 2.0, (getHeight() - d) / 2.0, d, d), TEXT);
            g.dispose();
            super.paintComponent(g0);
        }
    }

    static List<ChatRow> allRows = new ArrayList<>();
    static CircleBtn btnClearChat;
    static PillBtn btnConnect, btnCancelConn;
    static volatile boolean connecting;
    static int connGen;

    static ChatRow rowFor(String id) {
        for (ChatRow r : allRows) if (r.id.equals(id)) return r;
        return null;
    }

    /** chat list = all chats that match the search text */
    static void fillModel() {
        String f = chatFilter.toLowerCase(Locale.ROOT);
        listModel.clear();
        for (ChatRow r : allRows) {
            if (f.isEmpty() || (r.name != null && r.name.toLowerCase(Locale.ROOT).contains(f))
                    || (r.last != null && r.last.toLowerCase(Locale.ROOT).contains(f))) listModel.addElement(r);
        }
        if (deviceList != null) deviceList.repaint();
    }

    /** status line under the chat name while not connected */
    static String idleStatus() {
        ChatRow r = rowFor(peerId);
        return r != null && r.online && r.ip != null ? "Nearby - tap Connect to chat" : "Offline";
    }

    /** Connect / Cancel button in the chat header: tapping a chat never connects by itself any more */
    static void updateConnectUi() {
        SwingUtilities.invokeLater(() -> {
            if (btnConnect == null) return;
            ChatRow r = rowFor(peerId);
            boolean can = !peerId.isEmpty() && !connected && !connecting && r != null && r.online && r.ip != null;
            btnConnect.setVisible(can);
            btnCancelConn.setVisible(connecting && !connected);
            if (!connected && !connecting) {
                headerStatus.setText(idleStatus());
                headerStatus.setForeground(can ? PRIMARY : SUBTLE);
            }
            if (headerPanel != null) {
                headerPanel.revalidate();
                headerPanel.repaint();
            }
        });
    }

    static void startConnect(ChatRow r) {
        if (r == null || r.ip == null || connected || connecting) return;
        connecting = true;
        final int gen = ++connGen;
        updateConnectUi();
        final String ip = r.ip;
        final int port = r.port;
        new Thread(() -> {
            try {
                connectTo(ip, port);
            } finally {
                if (gen == connGen) connecting = false;
                updateConnectUi();
            }
        }, "qc-conn").start();
    }

    static void buildUi() {
        pickFont();
        loadSideW();
        headerAvatar = new AvatarIcon(40, 5);
        headerAvatar.tonal = true;
        frame = new JFrame("QuickChat Desktop");
        frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        winFile = new File(System.getProperty("user.home"), ".quickchat-desktop" + File.separator + "window.txt");
        frame.setIconImages(Arrays.asList(appIcon(32), appIcon(64), appIcon(128), appIcon(256)));
        frame.setSize(900, 640);
        frame.setMinimumSize(new Dimension(560, 440));
        restoreWindow();

        // ---- sidebar (chat-list look of the phone: tonal avatars, rounded selection)
        side = new JPanel(new BorderLayout(0, 10));
        side.setBackground(SIDEBAR);
        side.setBorder(BorderFactory.createEmptyBorder(16, 8, 14, 8));
        side.setPreferredSize(new Dimension(280, 100));
        JPanel titleBox = new JPanel();
        titleBox.setOpaque(false);
        titleBox.setBorder(BorderFactory.createEmptyBorder(0, 12, 6, 8));
        titleBox.setLayout(new BoxLayout(titleBox, BoxLayout.Y_AXIS));
        JLabel title = new JLabel("QuickChat", new ImageIcon(appIcon(34)), SwingConstants.LEFT);
        title.setIconTextGap(12);
        title.setFont(fontM(22));
        title.setForeground(TEXT);
        title.setAlignmentX(Component.LEFT_ALIGNMENT);
        JLabel sub = new JLabel("Chats");
        sub.setFont(font(Font.PLAIN, 12));
        sub.setForeground(SUBTLE);
        sub.setBorder(BorderFactory.createEmptyBorder(6, 2, 0, 0));
        sub.setAlignmentX(Component.LEFT_ALIGNMENT);
        titleBox.add(title);
        titleBox.add(sub);
        profileAvatar = new AvatarIcon(40);
        profileAvatar.tonal = true;
        profileAvatar.photo = myPhoto;
        profileAvatar.name = myName;
        profileLabel = new AvatarBtn(profileAvatar);
        profileLabel.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        profileLabel.setToolTipText("Settings");
        profileLabel.addMouseListener(new java.awt.event.MouseAdapter() {
            public void mouseClicked(java.awt.event.MouseEvent e) {
                openSettings();
            }
        });
        JPanel topRow = new JPanel(new BorderLayout());
        topRow.setOpaque(false);
        topRow.add(titleBox, BorderLayout.CENTER);
        JPanel pw = new JPanel(new BorderLayout());
        pw.setOpaque(false);
        pw.setBorder(BorderFactory.createEmptyBorder(0, 0, 0, 8));
        pw.add(profileLabel, BorderLayout.NORTH);
        topRow.add(pw, BorderLayout.EAST);
        loadChatPrefs();
        JPanel chatSelBar = new JPanel(new BorderLayout(4, 0));
        chatSelBar.setBackground(SIDEBAR);
        chatSelBar.setBorder(BorderFactory.createEmptyBorder(0, 0, 0, 4));
        chatSelClose = new CircleBtn(8);
        chatSelClose.setPreferredSize(new Dimension(40, 40));
        chatSelClose.setToolTipText("Cancel selection (Esc)");
        chatSelClose.addActionListener(e -> clearChatSel());
        chatSelCount = new JLabel("0 selected");
        chatSelCount.setFont(fontM(16));
        chatSelCount.setForeground(TEXT);
        chatSelPin = new CircleBtn(13);
        chatSelPin.setToolTipText("Pin");
        chatSelPin.addActionListener(e -> pinSelectedChats());
        chatSelUnpin = new CircleBtn(14);
        chatSelUnpin.setToolTipText("Unpin");
        chatSelUnpin.addActionListener(e -> pinSelectedChats());
        chatSelEdit = new CircleBtn(15);
        chatSelEdit.setToolTipText("Rename");
        chatSelEdit.addActionListener(e -> renameSelectedChat());
        chatSelDel = new CircleBtn(4);
        chatSelDel.setToolTipText("Delete");
        chatSelDel.addActionListener(e -> deleteSelectedChats());
        for (CircleBtn cb : new CircleBtn[]{chatSelPin, chatSelUnpin, chatSelEdit, chatSelDel}) cb.setPreferredSize(new Dimension(40, 40));
        chatSelUnpin.setVisible(false);
        JPanel selLeft = new JPanel(new GridBagLayout());
        selLeft.setOpaque(false);
        selLeft.add(chatSelClose);
        JPanel selFlow = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        selFlow.setOpaque(false);
        selFlow.add(chatSelPin);
        selFlow.add(chatSelUnpin);
        selFlow.add(chatSelEdit);
        selFlow.add(chatSelDel);
        JPanel selRightC = new JPanel(new GridBagLayout());
        selRightC.setOpaque(false);
        selRightC.add(selFlow);
        chatSelBar.add(selLeft, BorderLayout.WEST);
        chatSelBar.add(chatSelCount, BorderLayout.CENTER);
        chatSelBar.add(selRightC, BorderLayout.EAST);
        chatFader = new Fader(topRow, chatSelBar);
        searchBar = new SearchBar();
        JPanel searchWrap = new JPanel(new BorderLayout());
        searchWrap.setOpaque(false);
        searchWrap.setBorder(BorderFactory.createEmptyBorder(2, 6, 4, 6));
        searchWrap.add(searchBar, BorderLayout.CENTER);
        JPanel northBox = new JPanel(new BorderLayout(0, 6));
        northBox.setOpaque(false);
        northBox.add(chatFader, BorderLayout.NORTH);
        northBox.add(searchWrap, BorderLayout.SOUTH);
        side.add(northBox, BorderLayout.NORTH);

        deviceList = new JList<ChatRow>(listModel) {
            public boolean getScrollableTracksViewportWidth() {
                return true;          // always as wide as the sidebar: no left-right scrolling
            }

            protected void paintComponent(Graphics g0) {
                super.paintComponent(g0);
                if (listModel.isEmpty() && !chatFilter.isEmpty()) {
                    Graphics2D g = (Graphics2D) g0.create();
                    aa(g);
                    g.setFont(sysFont(Font.PLAIN, 14));
                    g.setColor(SUBTLE);
                    FontMetrics fm = g.getFontMetrics();
                    String t = "No chats found";
                    g.drawString(t, (getWidth() - fm.stringWidth(t)) / 2, 44);
                    g.dispose();
                }
            }
        };
        deviceList.setOpaque(false);
        deviceList.setFixedCellHeight(72);
        deviceList.setCellRenderer((list, d, i, sel, foc) -> {
            boolean cur = d.id.equals(peerId);
            final float sk = chatSelK.getOrDefault(d.id, 0f);
            JPanel p = new JPanel(new BorderLayout(14, 0)) {
                protected void paintComponent(Graphics g0) {
                    Graphics2D g = (Graphics2D) g0.create();
                    aa(g);
                    if (cur) {
                        g.setColor(HOVER);
                        g.fillRoundRect(0, 2, getWidth(), getHeight() - 4, 56, 56);
                    }
                    if (sk > 0f) {                         // selected: tonal highlight fades in / out
                        g.setComposite(AlphaComposite.SrcOver.derive(Math.min(1f, sk)));
                        g.setColor(PCONT);
                        g.fillRoundRect(0, 2, getWidth(), getHeight() - 4, 56, 56);
                    }
                    g.dispose();
                }
            };
            p.setOpaque(false);
            p.setBorder(BorderFactory.createEmptyBorder(8, 14, 8, 14));
            final AvatarIcon ic = new AvatarIcon(48);
            ic.tonal = true;
            ic.name = d.name == null ? "?" : d.name;
            ic.photo = peerPhoto(d.id);
            final boolean on = d.online;
            JLabel av = new JLabel(ic) {
                protected void paintComponent(Graphics g0) {
                    super.paintComponent(g0);
                    if (sk > 0f) {                         // round tick over the avatar: fade + small grow (88% -> 100%)
                        Graphics2D g = (Graphics2D) g0.create();
                        aa(g);
                        double cx = getWidth() / 2.0, cy = getHeight() / 2.0;
                        float sc = 0.88f + 0.12f * Math.min(1f, sk);
                        g.setComposite(AlphaComposite.SrcOver.derive(Math.min(1f, sk)));
                        g.translate(cx, cy);
                        g.scale(sc, sc);
                        g.translate(-cx, -cy);
                        g.setColor(PRIMARY);
                        int dm = Math.min(getWidth(), getHeight());
                        g.fillOval((int) (cx - dm / 2.0), (int) (cy - dm / 2.0), dm, dm);
                        ic(g, IC_CHECK, cx, cy, 26, ONPRIM);
                        g.dispose();
                    }
                    if (on && sk < 0.5f) {
                        Graphics2D g = (Graphics2D) g0.create();
                        aa(g);
                        int x = getWidth() - 15, y = getHeight() - 15;
                        g.setColor(cur ? HOVER : SIDEBAR);
                        g.fillOval(x - 2, y - 2, 16, 16);
                        g.setColor(new Color(0x2E7D32));
                        g.fillOval(x, y, 12, 12);
                        g.dispose();
                    }
                }
            };
            p.add(av, BorderLayout.WEST);
            JPanel t = new JPanel(new GridLayout(2, 1));
            t.setOpaque(false);
            JLabel a = new JLabel(d.name);
            a.setFont(d.name != null && baseFont.canDisplayUpTo(d.name) != -1 ? sysFont(Font.PLAIN, 16) : fontM(16));
            a.setForeground(TEXT);
            JLabel b = new JLabel(d.last.isEmpty() ? (d.online ? "Online" : "") : d.last);
            b.setFont(sysFont(Font.PLAIN, 13));
            b.setForeground(SUBTLE);
            t.add(a);
            t.add(b);
            p.add(t, BorderLayout.CENTER);
            JLabel tm = new JLabel(d.time, SwingConstants.RIGHT);
            tm.setFont(font(Font.PLAIN, 12));
            tm.setForeground(SUBTLE);
            tm.setVerticalAlignment(SwingConstants.TOP);
            if (d.pinned) {
                tm.setIcon(new Icon() {
                    public void paintIcon(Component c, Graphics g0, int x, int y) {
                        Graphics2D g = (Graphics2D) g0.create();
                        aa(g);
                        ic(g, IC_PIN, x + 7, y + 7, 14, SUBTLE);
                        g.dispose();
                    }

                    public int getIconWidth() {
                        return 14;
                    }

                    public int getIconHeight() {
                        return 14;
                    }
                });
                tm.setIconTextGap(4);
            }
            p.add(tm, BorderLayout.EAST);
            return p;
        });
        deviceList.addMouseListener(new java.awt.event.MouseAdapter() {
            public void mousePressed(java.awt.event.MouseEvent e) {
                if (!SwingUtilities.isRightMouseButton(e)) return;      // right click: selection mode on (or toggle)
                int ix = deviceList.locationToIndex(e.getPoint());
                if (ix >= 0 && deviceList.getCellBounds(ix, ix).contains(e.getPoint())) toggleChatSel(listModel.get(ix).id);
            }

            public void mouseClicked(java.awt.event.MouseEvent e) {
                if (!SwingUtilities.isLeftMouseButton(e)) return;
                int ix = deviceList.locationToIndex(e.getPoint());
                if (ix < 0 || !deviceList.getCellBounds(ix, ix).contains(e.getPoint())) return;
                if (chatSelMode()) toggleChatSel(listModel.get(ix).id);   // in selection mode a click selects / deselects
                else openChat(listModel.get(ix), false);      // opening a chat never connects by itself
            }
        });
        JScrollPane ds = new JScrollPane(deviceList, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        ds.setBorder(BorderFactory.createEmptyBorder());
        ds.setOpaque(false);
        ds.getViewport().setOpaque(false);
        slimScroll(ds);
        side.add(ds, BorderLayout.CENTER);

        JPanel bot = new JPanel();
        bot.setOpaque(false);
        bot.setBorder(BorderFactory.createEmptyBorder(0, 8, 0, 8));
        bot.setLayout(new BoxLayout(bot, BoxLayout.Y_AXIS));
        PillBtn open = new PillBtn("Open received folder", 2);
        open.addActionListener(e -> {
            try {
                Desktop.getDesktop().open(saveDir);
            } catch (Exception ex) {
                addSystem("Folder: " + saveDir);
            }
        });
        open.setAlignmentX(Component.LEFT_ALIGNMENT);
        open.setMaximumSize(new Dimension(Integer.MAX_VALUE, 44));
        bot.add(open);
        side.add(bot, BorderLayout.SOUTH);

        // ---- chat side: header on surfaceContainer, rounded surface chat area (like the phone)
        JPanel main = new JPanel(new BorderLayout());
        main.setBackground(SIDEBAR);

        JPanel header = new JPanel(new BorderLayout(12, 0));
        header.setBackground(SIDEBAR);
        header.setBorder(headerBorder());
        header.setPreferredSize(new Dimension(100, 64));
        headerPanel = header;
        CircleBtn btnMenu = new CircleBtn(5);
        btnMenu.setToolTipText("Sidebar (Ctrl+B)");
        btnMenu.addActionListener(e -> setSidebar(!sidebarOpen, true));
        headerAvatarLabel = new JLabel(headerAvatar);
        JPanel hw = new JPanel(new GridBagLayout());
        hw.setOpaque(false);
        hw.add(btnMenu);
        header.add(hw, BorderLayout.WEST);
        JPanel ht = new JPanel(new GridLayout(2, 1));
        ht.setOpaque(false);
        headerName = new JLabel("Not connected");
        headerName.setFont(fontM(16));
        headerName.setForeground(TEXT);
        headerStatus = new JLabel("Select a chat");
        headerStatus.setFont(font(Font.PLAIN, 12));
        headerStatus.setForeground(SUBTLE);
        ht.add(headerName);
        ht.add(headerStatus);
        HeaderProfile hprof = new HeaderProfile(headerAvatarLabel, ht, () -> {
            if (!peerId.isEmpty()) openMedia();
        });
        JPanel hcenter = new JPanel(new BorderLayout());
        hcenter.setOpaque(false);
        hcenter.add(hprof, BorderLayout.WEST);
        header.add(hcenter, BorderLayout.CENTER);
        CircleBtn btnTheme = new CircleBtn(3);
        btnTheme.setToolTipText("Dark / Light mode (Ctrl+D)");
        btnTheme.addActionListener(e -> toggleTheme());
        CircleBtn btnClear = new CircleBtn(4);
        btnClear.setToolTipText("Clear chat (this PC only)");
        btnClear.addActionListener(e -> {
            if (confirm("Clear chat?", "All messages of this chat will be removed from this PC.", "Clear", "Cancel")) clearChat();
        });
        btnClearChat = btnClear;
        btnConnect = new PillBtn("Connect", 1);
        btnConnect.setToolTipText("Connect to this device");
        btnConnect.addActionListener(e -> startConnect(rowFor(peerId)));
        btnConnect.setVisible(false);
        btnCancelConn = new PillBtn("Cancel", 2);
        btnCancelConn.setToolTipText("Cancel the connection request");
        btnCancelConn.addActionListener(e -> disconnect());
        btnCancelConn.setVisible(false);
        JPanel hb = new JPanel(new GridBagLayout());
        hb.setOpaque(false);
        GridBagConstraints hbc = new GridBagConstraints();
        hbc.gridy = 0;
        hbc.insets = new Insets(0, 0, 0, 6);
        hb.add(btnCancelConn, hbc);
        hb.add(btnConnect, hbc);
        hbc.insets = new Insets(0, 0, 0, 0);
        hb.add(btnClear, hbc);
        header.add(hb, BorderLayout.EAST);
        JPanel selBar = new JPanel(new BorderLayout(12, 0));
        selBar.setBackground(SIDEBAR);
        selBar.setBorder(headerBorder());
        selClose = new CircleBtn(8);
        selClose.setToolTipText("Cancel selection (Esc)");
        selClose.addActionListener(e -> clearSel());
        selCount = new JLabel("0 selected");
        selCount.setFont(fontM(20));
        selCount.setForeground(TEXT);
        selCopy = new CircleBtn(9);
        selCopy.setToolTipText("Copy");
        selCopy.addActionListener(e -> copySelected());
        selDel = new CircleBtn(4);
        selDel.setToolTipText("Delete");
        selDel.addActionListener(e -> deleteSelected());
        selFolder = new CircleBtn(10);
        selFolder.setToolTipText("Show in folder");
        selFolder.addActionListener(e -> {
            if (selSet.size() != 1) return;
            Bubble b = selSet.iterator().next();
            try {
                if (b.saved != null) Desktop.getDesktop().open(b.saved.getParentFile());
            } catch (Exception ex) {
                addSystem("Folder: " + b.saved.getParent());
            }
        });
        selFolder.setVisible(false);
        selLink = new CircleBtn(11);
        selLink.setToolTipText("Open link");
        selLink.addActionListener(e -> {
            if (selSet.size() != 1) return;
            String u = firstUrl(selSet.iterator().next().text);
            try {
                if (u != null) Desktop.getDesktop().browse(new URI(u));
            } catch (Exception ex) {
                addSystem("Link failed: " + ex.getMessage());
            }
        });
        selLink.setVisible(false);
        JPanel selRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        selRight.setOpaque(false);
        selRight.add(selFolder);
        selRight.add(selLink);
        selRight.add(selCopy);
        selRight.add(selDel);
        selBar.add(selClose, BorderLayout.WEST);
        selBar.add(selCount, BorderLayout.CENTER);
        selBar.add(selRight, BorderLayout.EAST);
        fader = new Fader(header, selBar);
        headerCards = fader;
        main.add(fader, BorderLayout.NORTH);

        chatBox = new JPanel();
        chatBox.setLayout(new BoxLayout(chatBox, BoxLayout.Y_AXIS));
        chatBox.setOpaque(false);
        emptyHint = new JPanel(new FlowLayout(FlowLayout.CENTER));
        emptyHint.setOpaque(false);
        JLabel eh = new JLabel("Select a chat, then type a message or drag & drop a file");
        eh.setFont(font(Font.PLAIN, 13));
        eh.setForeground(SUBTLE);
        emptyHint.setBorder(BorderFactory.createEmptyBorder(40, 0, 0, 0));
        emptyHint.add(eh);
        chatBox.add(emptyHint);
        JPanel holder = new TrackW();
        holder.setOpaque(false);
        holder.setBorder(BorderFactory.createEmptyBorder(8, 0, 10, 0));
        holder.add(chatBox, BorderLayout.NORTH);
        chatScroll = new JScrollPane(holder);
        chatScroll.setBorder(BorderFactory.createEmptyBorder());
        chatScroll.setOpaque(false);
        chatScroll.getViewport().setOpaque(false);
        chatScroll.getViewport().setScrollMode(JViewport.SIMPLE_SCROLL_MODE);
        chatScroll.getVerticalScrollBar().setUnitIncrement(18);
        slimScroll(chatScroll);
        RoundTop area = new RoundTop();
        area.add(chatScroll, BorderLayout.CENTER);

        JPanel inputBar = new JPanel(new BorderLayout(8, 0));
        inputBar.setOpaque(false);
        inputBar.setBorder(BorderFactory.createEmptyBorder(6, 8, 8, 8));
        btnAttach = new CircleBtn(0);
        btnAttach.setPreferredSize(new Dimension(48, 56));
        btnAttach.setToolTipText("Send files or a folder (Ctrl+O / Ctrl+Shift+O)");
        btnAttach.addActionListener(e -> showAttachMenu());
        btnAttach.setEnabled(false);
        btnSendText = new CircleBtn(1);
        btnSendText.setToolTipText("Send");
        btnSendText.addActionListener(e -> sendTyped());
        btnSendText.setEnabled(false);
        input = msgArea("Text message");
        input.setEnabled(false);
        styleInput();
        input.getInputMap().put(KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ENTER, 0), "qc-send");
        input.getActionMap().put("qc-send", new AbstractAction() {
            public void actionPerformed(java.awt.event.ActionEvent e) {
                sendTyped();
            }
        });
        input.getInputMap().put(KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ENTER, java.awt.event.InputEvent.SHIFT_DOWN_MASK), "insert-break");
        inputScroll = new JScrollPane(input, ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER) {
            public Dimension getPreferredSize() {
                int lh = input.getFontMetrics(input.getFont()).getHeight();
                int h = Math.min(input.getPreferredSize().height, lh * 5 + 32);
                return new Dimension(super.getPreferredSize().width, Math.max(56, h));
            }
        };
        inputScroll.setBorder(BorderFactory.createEmptyBorder());
        inputScroll.setOpaque(false);
        inputScroll.getViewport().setOpaque(false);
        input.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            void ch() {
                SwingUtilities.invokeLater(() -> {
                    inputScroll.revalidate();
                    inputScroll.getParent().getParent().revalidate();
                    inputScroll.getParent().repaint();
                });
            }

            public void insertUpdate(javax.swing.event.DocumentEvent e) {
                ch();
            }

            public void removeUpdate(javax.swing.event.DocumentEvent e) {
                ch();
            }

            public void changedUpdate(javax.swing.event.DocumentEvent e) {
                ch();
            }
        });
        int mask = Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx();
        input.getInputMap().put(KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_V, mask), "qc-paste");
        input.getActionMap().put("qc-paste", new AbstractAction() {
            public void actionPerformed(java.awt.event.ActionEvent e) {
                pasteClipboard();
            }
        });
        JPanel pill = new JPanel(new BorderLayout()) {
            protected void paintComponent(Graphics g0) {
                Graphics2D g = (Graphics2D) g0.create();
                aa(g);
                g.setColor(SURF);
                g.fillRoundRect(0, 0, getWidth(), getHeight(), 56, 56);
                if (input != null && input.hasFocus()) {          // soft focus ring
                    g.setColor(PRIMARY);
                    g.setStroke(new BasicStroke(1.6f));
                    g.drawRoundRect(1, 1, getWidth() - 3, getHeight() - 3, 54, 54);
                }
                g.dispose();
            }
        };
        pill.setOpaque(false);
        input.addFocusListener(new java.awt.event.FocusAdapter() {
            public void focusGained(java.awt.event.FocusEvent e) {
                pill.repaint();
            }

            public void focusLost(java.awt.event.FocusEvent e) {
                input.getCaret().setVisible(false);
                pill.repaint();
            }
        });
        // click anywhere outside the message bar: focus leaves the typing area (caret + ring go away)
        frame.getRootPane().setFocusable(true);
        Toolkit.getDefaultToolkit().addAWTEventListener(ev -> {
            if (ev.getID() != java.awt.event.MouseEvent.MOUSE_PRESSED || !input.hasFocus()) return;
            Component c = ((java.awt.event.MouseEvent) ev).getComponent();
            if (c == null || !SwingUtilities.isDescendingFrom(c, frame)) return;
            if (SwingUtilities.isDescendingFrom(c, pill.getParent())) return;
            frame.getRootPane().requestFocusInWindow();
        }, AWTEvent.MOUSE_EVENT_MASK);
        JPanel attachWrap = new JPanel(new BorderLayout());
        attachWrap.setOpaque(false);
        attachWrap.add(btnAttach, BorderLayout.SOUTH);
        JPanel sendWrap = new JPanel(new BorderLayout());
        sendWrap.setOpaque(false);
        sendWrap.add(btnSendText, BorderLayout.SOUTH);
        pill.add(attachWrap, BorderLayout.WEST);
        pill.add(inputScroll, BorderLayout.CENTER);
        inputBar.add(pill, BorderLayout.CENTER);
        dropFrom = pill;
        inputBar.add(sendWrap, BorderLayout.EAST);
        area.add(inputBar, BorderLayout.SOUTH);
        centerCards = new CardLayout();
        centerHost = new JPanel(centerCards);
        centerHost.setOpaque(false);
        centerHost.add(area, "chat");
        mediaHost = new JPanel(new BorderLayout());
        mediaHost.setOpaque(false);
        centerHost.add(mediaHost, "media");
        viewerHost = new JPanel(new BorderLayout());
        viewerHost.setBackground(Color.BLACK);
        centerHost.add(viewerHost, "viewer");
        main.add(centerHost, BorderLayout.CENTER);
        // the profile pill in the chat header (HeaderProfile) opens the shared media screen
        frame.addWindowListener(new java.awt.event.WindowAdapter() {
            public void windowActivated(java.awt.event.WindowEvent e) {
                unread = 0;
                frame.setTitle("QuickChat Desktop");
            }
        });

        // drag & drop files anywhere in the window: see installDrop() below (drop zone grows out of the message box)

        JPanel root = new JPanel(new BorderLayout());
        root.setBackground(SIDEBAR);
        // sideHost clips the sidebar: contents keep the chosen width (sideW, drag the right edge to resize) while the host slides = no re-layout of the list per frame
        mainPanel = main;
        sideSplit = new SideSplit();
        sideHost = new JPanel(null) {
            public void doLayout() {
                side.setBounds(getWidth() - sideW, 0, sideW, getHeight());
                sideSplit.setBounds(Math.max(0, getWidth() - 12), 0, Math.min(12, getWidth()), getHeight());
            }
        };
        sideHost.setBackground(SIDEBAR);
        sideHost.add(sideSplit);                 // first child = on top of the sidebar
        sideHost.add(side);
        sideHost.setPreferredSize(new Dimension(sideW, 100));
        root.add(sideHost, BorderLayout.WEST);
        root.add(main, BorderLayout.CENTER);
        frame.setContentPane(root);
        dropOverlay = new DropOverlay();
        frame.getLayeredPane().add(dropOverlay, JLayeredPane.DRAG_LAYER);
        installDrop(root);
        frame.setDropTarget(new java.awt.dnd.DropTarget(frame, java.awt.dnd.DnDConstants.ACTION_COPY, DROP_L, true));
        // shortcuts
        JRootPane rp = frame.getRootPane();
        int mk = Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx();
        bindKey(rp, KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_O, mk), "qc-open", () -> {
            if (connected) chooseFiles();
        });
        bindKey(rp, KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_O, mk | java.awt.event.InputEvent.SHIFT_DOWN_MASK), "qc-open-dir", () -> {
            if (connected) chooseFolder();
        });
        bindKey(rp, KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), "qc-sel-off", () -> {
            if (viewerOpen) closeViewer();
            else if (mediaOpen) closeMedia();
            else if (chatSelMode()) clearChatSel();
            else clearSel();
        });
        bindKey(rp, KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_B, mk), "qc-side", () -> setSidebar(!sidebarOpen, true));
        bindKey(rp, KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_F11, 0), "qc-full", () -> frame.setExtendedState(
                (frame.getExtendedState() & Frame.MAXIMIZED_BOTH) == Frame.MAXIMIZED_BOTH ? Frame.NORMAL : Frame.MAXIMIZED_BOTH));

        // responsive: sidebar auto-collapses on narrow windows, bubbles re-wrap, window size is remembered
        javax.swing.Timer resizeDebounce = new javax.swing.Timer(140, e -> {
            rewrapAll();
            saveWindow();
        });
        resizeDebounce.setRepeats(false);
        frame.addComponentListener(new java.awt.event.ComponentAdapter() {
            public void componentResized(java.awt.event.ComponentEvent e) {
                if (sidebarOpen && !sideAnimating && sideHost.getWidth() > sideMax()) applySideW(sideMax());
                boolean narrow = frame.getWidth() < 780;
                if (narrow != lastNarrow) {
                    lastNarrow = narrow;
                    setSidebar(!narrow, true);
                }
                resizeDebounce.restart();
            }

            public void componentMoved(java.awt.event.ComponentEvent e) {
                resizeDebounce.restart();
            }
        });
        frame.addWindowListener(new java.awt.event.WindowAdapter() {
            public void windowClosing(java.awt.event.WindowEvent e) {
                saveWindow();
                if (toTray && tray != null) {
                    frame.setVisible(false);
                } else {
                    System.exit(0);
                }
            }
        });
        lastNarrow = frame.getWidth() < 780;
        if (lastNarrow) setSidebar(false, false);
        setupTray();
        frame.setVisible(true);
    }

    static final int[] EMOJIS = {0x1F600, 0x1F601, 0x1F602, 0x1F923, 0x1F60A, 0x1F60D, 0x1F618, 0x1F60E,
            0x1F914, 0x1F62D, 0x1F621, 0x1F44D, 0x1F44E, 0x1F44F, 0x1F64F, 0x1F4AA,
            0x2764, 0x1F525, 0x1F389, 0x1F60B, 0x1F634, 0x1F62E, 0x1F622, 0x1F973,
            0x1F917, 0x1F648, 0x1F440, 0x2705, 0x274C, 0x2B50, 0x1F680, 0x1F4AF};

    static void showEmoji(Component anchor) {
        QcMenu m = new QcMenu();
        JPanel g = new JPanel(new GridLayout(4, 8, 2, 2));
        g.setOpaque(false);
        g.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
        for (int cp : EMOJIS) {
            final String e = new String(Character.toChars(cp));
            JButton b = new JButton(e) {
                protected void paintComponent(Graphics g0) {
                    if (getModel().isRollover()) {
                        Graphics2D g = (Graphics2D) g0.create();
                        aa(g);
                        g.setColor(HOVER);
                        g.fillRoundRect(0, 0, getWidth(), getHeight(), 24, 24);
                        g.dispose();
                    }
                    super.paintComponent(g0);
                }
            };
            b.setFont(emojiFont);
            b.setForeground(TEXT);
            b.setContentAreaFilled(false);
            b.setBorderPainted(false);
            b.setFocusPainted(false);
            b.setOpaque(false);
            b.setMargin(new Insets(4, 6, 4, 6));
            b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            b.addActionListener(ev -> {
                input.replaceSelection(e);
                m.setVisible(false);
                input.requestFocusInWindow();
            });
            g.add(b);
        }
        m.add(g);
        Dimension d = m.getPreferredSize();
        m.show(anchor, anchor.getWidth() - d.width + 20, -d.height + 8);
    }

    @SuppressWarnings("unchecked")
    static void pasteClipboard() {
        try {
            java.awt.datatransfer.Transferable t = Toolkit.getDefaultToolkit().getSystemClipboard().getContents(null);
            if (t != null && connected && t.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                sendFiles((List<File>) t.getTransferData(DataFlavor.javaFileListFlavor));
                return;
            }
            if (t != null && connected && t.isDataFlavorSupported(DataFlavor.imageFlavor)) {
                Image im = (Image) t.getTransferData(DataFlavor.imageFlavor);
                java.awt.image.BufferedImage bi = new java.awt.image.BufferedImage(im.getWidth(null), im.getHeight(null),
                        java.awt.image.BufferedImage.TYPE_INT_RGB);
                Graphics2D g = bi.createGraphics();
                g.drawImage(im, 0, 0, null);
                g.dispose();
                File f = new File(System.getProperty("java.io.tmpdir"),
                        "image-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date()) + ".png");
                javax.imageio.ImageIO.write(bi, "png", f);
                f.deleteOnExit();
                sendFiles(Arrays.asList(f));
                return;
            }
        } catch (Exception ignored) {
        }
        input.paste();
    }


    // ================================================================ media: previews, picture blocks, viewer, ffmpeg
    static String extOf(String n) {
        int i = n.lastIndexOf('.');
        return i < 0 ? "" : n.substring(i + 1).toLowerCase(Locale.ROOT);
    }

    static boolean isImgName(String n) {
        return !n.endsWith("/") && IMG_EXT.contains(extOf(n));
    }

    static boolean isVidName(String n) {
        String e = extOf(n);
        return !n.endsWith("/") && (V_EXT.contains(e) || e.equals("m4v"));
    }

    static boolean isMediaFile(File f) {
        return f != null && f.isFile() && (isImgName(f.getName()) || isVidName(f.getName()));
    }

    static final ExecutorService VIEW_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "qc-viewer");
        t.setDaemon(true);
        return t;
    });

    // ---- pictures: EXIF orientation (phone photos) + reader that keeps the aspect ratio
    static int rd16(byte[] d, int p, boolean le) {
        return le ? (d[p] & 0xFF) | ((d[p + 1] & 0xFF) << 8) : ((d[p] & 0xFF) << 8) | (d[p + 1] & 0xFF);
    }

    static int rd32(byte[] d, int p, boolean le) {
        return le ? rd16(d, p, true) | (rd16(d, p + 2, true) << 16) : (rd16(d, p, false) << 16) | rd16(d, p + 2, false);
    }

    static int exifOrientation(File f) {
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            if (r.readUnsignedShort() != 0xFFD8) return 1;
            for (int guard = 0; guard < 40; guard++) {
                int m = r.readUnsignedShort();
                if ((m & 0xFF00) != 0xFF00 || m == 0xFFDA) return 1;
                int len = r.readUnsignedShort();
                if (m == 0xFFE1) {
                    byte[] d = new byte[len - 2];
                    r.readFully(d);
                    if (d.length < 20 || d[0] != 'E' || d[1] != 'x' || d[2] != 'i' || d[3] != 'f') return 1;
                    boolean le = d[6] == 'I';
                    int ifd = 6 + rd32(d, 10, le);
                    int n = rd16(d, ifd, le);
                    for (int i = 0; i < n; i++) {
                        int e = ifd + 2 + i * 12;
                        if (e + 12 > d.length) break;
                        if (rd16(d, e, le) == 0x0112) return rd16(d, e + 8, le);
                    }
                    return 1;
                }
                r.skipBytes(len - 2);
            }
        } catch (Throwable ignored) {
        }
        return 1;
    }

    static java.awt.image.BufferedImage orient(java.awt.image.BufferedImage im, int o) {
        if (o <= 1 || o > 8) return im;
        int w = im.getWidth(), h = im.getHeight();
        boolean swap = o >= 5;
        java.awt.image.BufferedImage out = new java.awt.image.BufferedImage(swap ? h : w, swap ? w : h, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.awt.geom.AffineTransform at = new java.awt.geom.AffineTransform();
        switch (o) {
            case 2: at.setTransform(-1, 0, 0, 1, w, 0); break;
            case 3: at.setTransform(-1, 0, 0, -1, w, h); break;
            case 4: at.setTransform(1, 0, 0, -1, 0, h); break;
            case 5: at.setTransform(0, 1, 1, 0, 0, 0); break;
            case 6: at.setTransform(0, 1, -1, 0, h, 0); break;
            case 7: at.setTransform(0, -1, -1, 0, h, w); break;
            default: at.setTransform(0, -1, 1, 0, 0, w); break;
        }
        Graphics2D g = out.createGraphics();
        g.drawImage(im, at, null);
        g.dispose();
        return out;
    }

    /** picture decoded so that its longest side is between maxPx and 2*maxPx (never cropped), phone rotation applied */
    static java.awt.image.BufferedImage readFit(File f, int maxPx) {
        try (javax.imageio.stream.ImageInputStream in = javax.imageio.ImageIO.createImageInputStream(f)) {
            Iterator<javax.imageio.ImageReader> it = javax.imageio.ImageIO.getImageReaders(in);
            if (!it.hasNext()) return null;
            javax.imageio.ImageReader r = it.next();
            try {
                r.setInput(in, true, true);
                int w = r.getWidth(0), h = r.getHeight(0);
                javax.imageio.ImageReadParam pr = r.getDefaultReadParam();
                int sub = Math.max(1, Math.max(w, h) / maxPx);
                pr.setSourceSubsampling(sub, sub, 0, 0);
                java.awt.image.BufferedImage b = r.read(0, pr);
                if (b == null) return null;
                return orient(b, "jpg jpeg".contains(extOf(f.getName())) ? exifOrientation(f) : 1);
            } finally {
                r.dispose();
            }
        } catch (Throwable e) {
            return null;
        }
    }

    static final Map<String, java.awt.image.BufferedImage> THUMBC = Collections.synchronizedMap(
            new LinkedHashMap<String, java.awt.image.BufferedImage>(64, 0.75f, true) {
                protected boolean removeEldestEntry(Map.Entry<String, java.awt.image.BufferedImage> e) {
                    return size() > 160;
                }
            });

    static java.awt.image.BufferedImage mediaThumb(File f, int px) {
        String key = f.getAbsolutePath() + "|" + f.lastModified() + "|" + px;
        java.awt.image.BufferedImage b = THUMBC.get(key);
        if (b != null) return b;
        b = isVidName(f.getName()) ? Ff.thumb(f, px) : readFit(f, px);
        if (b != null) THUMBC.put(key, b);
        return b;
    }

    static java.awt.image.BufferedImage cachedThumb(File f, int px) {
        return THUMBC.get(f.getAbsolutePath() + "|" + f.lastModified() + "|" + px);
    }

    static void thumbAsync(File f, int px, java.util.function.Consumer<java.awt.image.BufferedImage> done) {
        java.awt.image.BufferedImage c = cachedThumb(f, px);
        if (c != null) {
            done.accept(c);
            return;
        }
        THUMBS.execute(() -> {
            java.awt.image.BufferedImage b = mediaThumb(f, px);
            SwingUtilities.invokeLater(() -> done.accept(b));
        });
    }

    // ---- ffmpeg (optional): video thumbnails + in-app playback. Looked up next to the jar, in ~/.quickchat-desktop, then PATH.
    static class Ff {
        static volatile String bin;
        static volatile boolean searched;

        static class Info {
            double dur;
            int w, h, rot;
            double fps = 30;
            boolean audio;
        }

        static synchronized String find() {
            if (searched) return bin;
            boolean win = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
            String exe = win ? "ffmpeg.exe" : "ffmpeg";
            List<String> c = new ArrayList<>();
            try {
                File jar = new File(QuickChatDesktop.class.getProtectionDomain().getCodeSource().getLocation().toURI());
                c.add(new File(jar.isDirectory() ? jar : jar.getParentFile(), exe).getPath());
            } catch (Exception ignored) {
            }
            c.add(new File(System.getProperty("user.dir"), exe).getPath());
            c.add(new File(System.getProperty("user.home"), ".quickchat-desktop" + File.separator + exe).getPath());
            c.add("ffmpeg");
            for (String p : c) {
                if (p.contains(File.separator) && !new File(p).isFile()) continue;
                try {
                    Process pr = new ProcessBuilder(p, "-version").redirectErrorStream(true).start();
                    pr.getOutputStream().close();
                    pr.getInputStream().readAllBytes();
                    if (pr.waitFor(5, TimeUnit.SECONDS) && pr.exitValue() == 0) {
                        bin = p;
                        break;
                    }
                    pr.destroyForcibly();
                } catch (Exception ignored) {
                }
            }
            searched = true;
            return bin;
        }

        static Info probe(File f) {
            String b = find();
            if (b == null) return null;
            try {
                Process p = new ProcessBuilder(b, "-hide_banner", "-nostdin", "-i", f.getAbsolutePath())
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                p.getOutputStream().close();
                String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
                p.waitFor(5, TimeUnit.SECONDS);
                Info in = new Info();
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("Duration: (\\d+):(\\d+):(\\d+(?:\\.\\d+)?)").matcher(err);
                if (m.find())
                    in.dur = Integer.parseInt(m.group(1)) * 3600 + Integer.parseInt(m.group(2)) * 60 + Double.parseDouble(m.group(3));
                java.util.regex.Pattern pSize = java.util.regex.Pattern.compile("[\\s,](\\d{2,5})x(\\d{2,5})[\\s,\\[]");
                java.util.regex.Pattern pFps = java.util.regex.Pattern.compile("([\\d.]+) fps");
                java.util.regex.Pattern pRot = java.util.regex.Pattern.compile("rotate\\s*:\\s*(-?\\d+)|rotation of (-?[\\d.]+) degrees");
                for (String line : err.split("\n")) {
                    if (line.contains("Video:") && in.w == 0) {
                        java.util.regex.Matcher mm = pSize.matcher(line);
                        if (mm.find()) {
                            in.w = Integer.parseInt(mm.group(1));
                            in.h = Integer.parseInt(mm.group(2));
                        }
                        java.util.regex.Matcher mf = pFps.matcher(line);
                        if (mf.find()) {
                            try {
                                double v = Double.parseDouble(mf.group(1));
                                if (v > 1 && v < 121) in.fps = Math.min(30, v);
                            } catch (Exception ignored) {
                            }
                        }
                    } else if (line.contains("Audio:")) {
                        in.audio = true;
                    }
                    java.util.regex.Matcher mr = pRot.matcher(line);
                    if (mr.find()) {
                        double v = Double.parseDouble(mr.group(1) != null ? mr.group(1) : mr.group(2));
                        in.rot = ((int) Math.round(v) % 360 + 360) % 360;
                    }
                }
                return in;
            } catch (Exception e) {
                return null;
            }
        }

        static java.awt.image.BufferedImage thumb(File f, int px) {
            String b = find();
            if (b == null) return null;
            Info in = probe(f);
            double t = in != null && in.dur > 2 ? 1.0 : 0.0;
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    Process p = new ProcessBuilder(b, "-v", "error", "-nostdin", "-ss", String.format(Locale.ROOT, "%.2f", t),
                            "-i", f.getAbsolutePath(), "-frames:v", "1",
                            "-vf", "scale=" + px + ":" + px + ":force_original_aspect_ratio=decrease",
                            "-f", "image2pipe", "-vcodec", "png", "-")
                            .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                    p.getOutputStream().close();
                    byte[] out = p.getInputStream().readAllBytes();
                    p.waitFor(10, TimeUnit.SECONDS);
                    if (out.length > 0) {
                        java.awt.image.BufferedImage im = javax.imageio.ImageIO.read(new ByteArrayInputStream(out));
                        if (im != null) return im;
                    }
                } catch (Exception ignored) {
                }
                t = 0;
            }
            return null;
        }
    }

    /** plays a video with ffmpeg: raw frames -> Swing, audio -> javax.sound (audio line is the master clock) */
    static class FfPlayer {
        final File file;
        final Ff.Info info;
        final int cw, ch;
        final double fps;
        volatile double pos;
        volatile boolean paused = true, ended, closed, muted, audioDone;
        volatile int gen;
        volatile boolean audioStarted, framePending;
        Process vp, ap;
        volatile javax.sound.sampled.SourceDataLine line;
        volatile double startPos, wallAcc;
        volatile long wallT0;
        final java.util.function.Consumer<java.awt.image.BufferedImage> onFrame;
        final Runnable onEnd, onFail;

        FfPlayer(File f, Ff.Info in, java.util.function.Consumer<java.awt.image.BufferedImage> onFrame, Runnable onEnd, Runnable onFail) {
            this.file = f;
            this.info = in;
            this.onFrame = onFrame;
            this.onEnd = onEnd;
            this.onFail = onFail;
            this.fps = in.fps > 1 ? in.fps : 30;
            int sw = in.w, sh = in.h;
            if (in.rot == 90 || in.rot == 270) {
                sw = in.h;
                sh = in.w;
            }
            int boxW = sw >= sh ? 1024 : 576, boxH = sw >= sh ? 576 : 1024;
            double s = Math.min(1.0, Math.min((double) boxW / sw, (double) boxH / sh));
            cw = Math.max(2, ((int) Math.round(sw * s)) & ~1);
            ch = Math.max(2, ((int) Math.round(sh * s)) & ~1);
        }

        double clock() {
            javax.sound.sampled.SourceDataLine l = line;
            if (l != null && !audioDone) return startPos + (audioStarted ? l.getMicrosecondPosition() / 1e6 : 0);
            return startPos + wallAcc + (wallT0 != 0 ? (System.nanoTime() - wallT0) / 1e9 : 0);
        }

        synchronized void start(double from, boolean startPaused) {
            stopProcs();
            final int g = ++gen;
            ended = false;
            audioDone = false;
            audioStarted = false;
            startPos = Math.max(0, from);
            pos = startPos;
            paused = startPaused;
            wallAcc = 0;
            wallT0 = startPaused ? 0 : System.nanoTime();
            String bin = Ff.bin;
            final String ss = String.format(Locale.ROOT, "%.3f", startPos);
            final String path = file.getAbsolutePath();
            try {
                vp = new ProcessBuilder(bin, "-v", "error", "-nostdin", "-ss", ss, "-i", path, "-an", "-sn",
                        "-vf", String.format(Locale.ROOT, "fps=%.3f,scale=%d:%d", fps, cw, ch),
                        "-f", "rawvideo", "-pix_fmt", "bgr24", "-")
                        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                vp.getOutputStream().close();
            } catch (Exception e) {
                if (onFail != null) SwingUtilities.invokeLater(onFail);
                return;
            }
            final Process vproc = vp;
            if (info.audio) {
                try {
                    javax.sound.sampled.AudioFormat af = new javax.sound.sampled.AudioFormat(44100f, 16, 2, true, false);
                    final javax.sound.sampled.SourceDataLine l = javax.sound.sampled.AudioSystem.getSourceDataLine(af);
                    l.open(af, 44100 * 4 / 4);
                    ap = new ProcessBuilder(bin, "-v", "error", "-nostdin", "-ss", ss, "-i", path, "-vn", "-sn",
                            "-f", "s16le", "-ar", "44100", "-ac", "2", "-")
                            .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                    ap.getOutputStream().close();
                    line = l;
                    if (!startPaused) l.start();
                    final Process aproc = ap;
                    Thread at = new Thread(() -> audioLoop(g, l, aproc), "qc-aud");
                    at.setDaemon(true);
                    at.start();
                } catch (Throwable t) {
                    line = null;
                    if (ap != null) ap.destroyForcibly();
                    ap = null;
                }
            }
            Thread vt = new Thread(() -> videoLoop(g, vproc), "qc-vid");
            vt.setDaemon(true);
            vt.start();
        }

        void audioLoop(int g, javax.sound.sampled.SourceDataLine l, Process p) {
            byte[] buf = new byte[4096];
            try (InputStream in = p.getInputStream()) {
                while (gen == g) {
                    int n = in.readNBytes(buf, 0, buf.length);
                    if (n <= 0) break;
                    n -= n % 4;
                    if (muted) Arrays.fill(buf, 0, n, (byte) 0);
                    int off = 0;
                    while (off < n && gen == g) off += l.write(buf, off, n - off);
                    audioStarted = true;
                }
                if (gen == g) {                              // audio is shorter than the picture: carry on with the wall clock
                    l.drain();
                    wallAcc = l.getMicrosecondPosition() / 1e6;
                    wallT0 = paused ? 0 : System.nanoTime();
                    audioDone = true;
                }
            } catch (Throwable ignored) {
            }
        }

        void videoLoop(int g, Process p) {
            int n = 0;
            long lastShown = 0;
            try (InputStream in = new BufferedInputStream(p.getInputStream(), 1 << 20)) {
                while (gen == g) {
                    java.awt.image.BufferedImage im = new java.awt.image.BufferedImage(cw, ch, java.awt.image.BufferedImage.TYPE_3BYTE_BGR);
                    byte[] d = ((java.awt.image.DataBufferByte) im.getRaster().getDataBuffer()).getData();
                    if (in.readNBytes(d, 0, d.length) < d.length) break;
                    double pts = startPos + n / fps;
                    n++;
                    if (n > 1) {
                        while (gen == g) {
                            if (paused) {
                                Thread.sleep(25);
                                continue;
                            }
                            double ahead = pts - clock();
                            if (ahead <= 0.005) break;
                            Thread.sleep((long) Math.max(1, Math.min(20, ahead * 1000)));
                        }
                        if (gen != g) return;
                        long now = System.nanoTime();
                        if (clock() - pts > 0.25 && now - lastShown < 200_000_000L) continue;     // too late: drop (but show one every 0.2 s)
                        lastShown = now;
                    }
                    pos = pts;
                    if (!framePending) {
                        framePending = true;
                        final java.awt.image.BufferedImage fim = im;
                        SwingUtilities.invokeLater(() -> {
                            framePending = false;
                            if (gen == g) onFrame.accept(fim);
                        });
                    }
                }
            } catch (Exception ignored) {
            }
            if (gen != g) return;
            if (n == 0) {
                if (onFail != null) SwingUtilities.invokeLater(onFail);
            } else {
                ended = true;
                paused = true;
                if (info.dur > 0) pos = info.dur;
                if (onEnd != null) SwingUtilities.invokeLater(onEnd);
            }
        }

        synchronized void pause() {
            if (paused) return;
            paused = true;
            if (wallT0 != 0) wallAcc += (System.nanoTime() - wallT0) / 1e9;
            wallT0 = 0;
            javax.sound.sampled.SourceDataLine l = line;
            if (l != null) l.stop();
        }

        synchronized void resume() {
            if (closed) return;
            if (ended) {
                start(0, false);
                return;
            }
            if (!paused) return;
            paused = false;
            wallT0 = System.nanoTime();
            javax.sound.sampled.SourceDataLine l = line;
            if (l != null) l.start();
        }

        synchronized void seek(double to) {
            double max = info.dur > 0 ? Math.max(0, info.dur - 0.2) : Double.MAX_VALUE;
            start(Math.max(0, Math.min(max, to)), paused && !ended);
        }

        synchronized void stopProcs() {
            gen++;
            if (vp != null) vp.destroyForcibly();
            if (ap != null) ap.destroyForcibly();
            vp = ap = null;
            javax.sound.sampled.SourceDataLine l = line;
            line = null;
            if (l != null) {
                try {
                    l.stop();
                    l.flush();
                    l.close();
                } catch (Throwable ignored) {
                }
            }
        }

        synchronized void close() {
            closed = true;
            stopProcs();
        }
    }

    static String fmtTime(double s) {
        int t = (int) Math.max(0, Math.round(s));
        return t >= 3600 ? String.format("%d:%02d:%02d", t / 3600, t / 60 % 60, t % 60) : String.format("%d:%02d", t / 60, t % 60);
    }

    // ---- picture / video preview inside a chat bubble (one item) or a block of 2..4 tiles (+N)
    static class MediaTile extends JComponent {
        static final int GW = 280, GAP = 3;
        final Bubble b;

        MediaTile(Bubble b) {
            this.b = b;
            setOpaque(false);
        }

        List<Bubble> items() {
            return b.cluster != null ? b.cluster : Collections.singletonList(b);
        }

        int[][] rects(int count, int w) {
            int[][] r = new int[count][];
            int half = (w - GAP) / 2;
            switch (count) {
                case 2: {
                    int h = Math.round(half * 1.3f);
                    r[0] = new int[]{0, 0, half, h};
                    r[1] = new int[]{half + GAP, 0, w, h};
                    break;
                }
                case 3: {
                    int top = Math.round(w * 0.66f), low = Math.round(half * 0.9f);
                    r[0] = new int[]{0, 0, w, top};
                    r[1] = new int[]{0, top + GAP, half, top + GAP + low};
                    r[2] = new int[]{half + GAP, top + GAP, w, top + GAP + low};
                    break;
                }
                default: {
                    r[0] = new int[]{0, 0, half, half};
                    r[1] = new int[]{half + GAP, 0, w, half};
                    r[2] = new int[]{0, half + GAP, half, half * 2 + GAP};
                    r[3] = new int[]{half + GAP, half + GAP, w, half * 2 + GAP};
                }
            }
            return r;
        }

        Dimension dim() {
            if (b.cluster != null) {
                int hh = 0;
                for (int[] q : rects(Math.min(4, b.cluster.size()), GW)) hh = Math.max(hh, q[3]);
                return new Dimension(GW, hh);
            }
            double ratio = b.thumb != null ? (double) b.thumb.getWidth() / b.thumb.getHeight()
                    : (b.saved != null && isVidName(b.saved.getName()) ? 16 / 9.0 : 4 / 3.0);
            int maxW = 300, maxH = 340, minW = 110;
            int w = maxW, h = (int) Math.round(w / ratio);
            if (h > maxH) {
                h = maxH;
                w = Math.max(minW, (int) Math.round(h * ratio));
            }
            return new Dimension(w, Math.max(60, h));
        }

        public Dimension getPreferredSize() {
            return dim();
        }

        public Dimension getMinimumSize() {
            return dim();
        }

        public Dimension getMaximumSize() {
            return dim();
        }

        /** which item of the block is at p (0 for a single picture) */
        int hit(Point p) {
            if (b.cluster == null) return 0;
            int[][] r = rects(Math.min(4, b.cluster.size()), getWidth());
            for (int i = 0; i < r.length; i++) if (p.x >= r[i][0] && p.x < r[i][2] && p.y >= r[i][1] && p.y < r[i][3]) return i;
            return 0;
        }

        void ensureThumb(final Bubble t) {
            if (t.thumb != null || t.thumbReq || t.saved == null) return;
            t.thumbReq = true;
            thumbAsync(t.saved, 360, im -> {
                t.thumb = im;
                Bubble head = t.cluster != null ? t.cluster.get(0) : t;
                if (head.mtile != null) {
                    keepBottom(() -> head.mtile.revalidate());
                    head.mtile.repaint();
                }
            });
        }

        protected void paintComponent(Graphics g0) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            java.awt.image.BufferedImage buf = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = buf.createGraphics();
            aa(g);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            List<Bubble> its = items();
            if (b.cluster == null) {
                drawTile(g, b, 0, 0, w, h, 0);
            } else {
                g.setColor(alpha(OUTLINE, 110));
                g.fillRect(0, 0, w, h);
                int[][] r = rects(Math.min(4, its.size()), w);
                for (int i = 0; i < r.length; i++)
                    drawTile(g, its.get(i), r[i][0], r[i][1], r[i][2] - r[i][0], r[i][3] - r[i][1], i == 3 && its.size() > 4 ? its.size() - 4 : 0);
            }
            java.awt.geom.Area outside = new java.awt.geom.Area(new Rectangle(0, 0, w, h));      // round the outer corners
            outside.subtract(new java.awt.geom.Area(new RoundRectangle2D.Float(0, 0, w, h, 34, 34)));
            g.setClip(null);
            g.setComposite(AlphaComposite.Clear);
            g.fill(outside);
            g.dispose();
            g0.drawImage(buf, 0, 0, null);
        }

        void drawTile(Graphics2D g, Bubble t, int x, int y, int w, int h, int extra) {
            ensureThumb(t);
            Shape old = g.getClip();
            g.clipRect(x, y, w, h);
            java.awt.image.BufferedImage im = t.thumb;
            boolean vid = t.saved != null && isVidName(t.saved.getName());
            if (im != null) {
                double sc = Math.max((double) w / im.getWidth(), (double) h / im.getHeight());
                int dw = (int) Math.ceil(im.getWidth() * sc), dh = (int) Math.ceil(im.getHeight() * sc);
                g.drawImage(im, x + (w - dw) / 2, y + (h - dh) / 2, dw, dh, null);
            } else {
                g.setColor(vid ? new Color(0x2B2B30) : new Color(0x9E9E9E));
                g.fillRect(x, y, w, h);
            }
            if (extra > 0) {
                g.setColor(new Color(0, 0, 0, 136));
                g.fillRect(x, y, w, h);
                g.setColor(Color.WHITE);
                g.setFont(fontM(26));
                String s = "+" + extra;
                FontMetrics fm = g.getFontMetrics();
                g.drawString(s, x + (w - fm.stringWidth(s)) / 2, y + (h + fm.getAscent() - fm.getDescent()) / 2);
            } else if (vid) {
                int d = Math.min(46, Math.min(w, h) / 2);
                double cx = x + w / 2.0, cy = y + h / 2.0;
                g.setColor(new Color(0, 0, 0, 120));
                g.fill(new Ellipse2D.Double(cx - d / 2.0, cy - d / 2.0, d, d));
                Path2D.Double tri = new Path2D.Double();
                double a = d * 0.17;
                tri.moveTo(cx - a * 0.8, cy - a * 1.15);
                tri.lineTo(cx + a * 1.3, cy);
                tri.lineTo(cx - a * 0.8, cy + a * 1.15);
                tri.closePath();
                g.setColor(Color.WHITE);
                g.fill(tri);
            }
            g.setClip(old);
        }
    }

    /** keep the chat glued to the bottom while a preview changes its height */
    static void keepBottom(Runnable change) {
        JScrollBar sb = chatScroll.getVerticalScrollBar();
        final boolean atEnd = sb.getValue() + sb.getVisibleAmount() >= sb.getMaximum() - 60;
        change.run();
        chatBox.revalidate();
        if (atEnd) SwingUtilities.invokeLater(() -> sb.setValue(sb.getMaximum()));
    }

    static boolean sameDay(long a, long b) {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyyMMdd");
        return f.format(new Date(a)).equals(f.format(new Date(b)));
    }

    /** 2 or more pictures / videos from the same side within 10 minutes become one block (first bubble shows it) */
    static void rebuildClusters() {
        List<List<Bubble>> runs = new ArrayList<>();
        List<Bubble> run = new ArrayList<>();
        for (Component c : chatBox.getComponents()) {
            Object o = c instanceof JComponent ? ((JComponent) c).getClientProperty("b") : null;
            Bubble b = o instanceof Bubble ? (Bubble) o : null;
            if (b != null && b.mtile != null) {
                if (!run.isEmpty()) {
                    Bubble a = run.get(run.size() - 1);
                    if (a.mine != b.mine || Math.abs(b.ms - a.ms) > 10 * 60000L || !sameDay(a.ms, b.ms)) {
                        runs.add(run);
                        run = new ArrayList<>();
                    }
                }
                run.add(b);
            } else if (!run.isEmpty()) {
                runs.add(run);
                run = new ArrayList<>();
            }
        }
        if (!run.isEmpty()) runs.add(run);
        for (List<Bubble> r : runs) {
            boolean grid = r.size() >= 2;
            for (int i = 0; i < r.size(); i++) {
                Bubble b = r.get(i);
                b.cluster = grid ? r : null;
                if (b.row != null) b.row.setVisible(!grid || i == 0);
                b.mtile.revalidate();
                b.mtile.repaint();
            }
        }
        chatBox.revalidate();
        chatBox.repaint();
    }

    static void openViewerFor(Bubble target) {
        List<File> files = new ArrayList<>();
        int idx = 0;
        for (Component c : chatBox.getComponents()) {
            Object o = c instanceof JComponent ? ((JComponent) c).getClientProperty("b") : null;
            if (!(o instanceof Bubble)) continue;
            Bubble x = (Bubble) o;
            if (x.mtile != null && x.saved != null && x.saved.exists()) {
                if (x == target) idx = files.size();
                files.add(x.saved);
            }
        }
        openViewer(files, idx, "chat");
    }

    // ---- full screen (inside the app) viewer: pictures zoom / pan, videos play
    static Viewer viewer;
    static boolean viewerOpen;
    static String viewerReturn = "chat";
    static JPanel viewerHost;

    static void openViewer(List<File> files, int idx, String returnCard) {
        if (files.isEmpty()) return;
        clearSel();
        if (viewer != null) viewer.dispose();
        viewer = new Viewer(files, Math.max(0, Math.min(idx, files.size() - 1)));
        viewerReturn = returnCard;
        viewerHost.removeAll();
        viewerHost.add(viewer, BorderLayout.CENTER);
        viewerOpen = true;
        headerCards.setVisible(false);
        centerCards.show(centerHost, "viewer");
        viewerHost.revalidate();
        viewer.requestFocusInWindow();
    }

    static void closeViewer() {
        if (!viewerOpen) return;
        viewerOpen = false;
        if (viewer != null) viewer.dispose();
        viewer = null;
        viewerHost.removeAll();
        if (viewerReturn.equals("media") && mediaOpen) {
            centerCards.show(centerHost, "media");
        } else {
            headerCards.setVisible(true);
            centerCards.show(centerHost, "chat");
            if (input != null) input.requestFocusInWindow();
        }
    }

    static class NavBtn extends JComponent {
        final boolean left;
        boolean hov;

        NavBtn(boolean left, Runnable r) {
            this.left = left;
            setPreferredSize(new Dimension(72, 72));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            addMouseListener(new java.awt.event.MouseAdapter() {
                public void mouseClicked(java.awt.event.MouseEvent e) {
                    r.run();
                }

                public void mouseEntered(java.awt.event.MouseEvent e) {
                    hov = true;
                    repaint();
                }

                public void mouseExited(java.awt.event.MouseEvent e) {
                    hov = false;
                    repaint();
                }
            });
        }

        protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            aa(g);
            double cx = getWidth() / 2.0, cy = getHeight() / 2.0;
            g.setColor(new Color(255, 255, 255, hov ? 70 : 34));
            g.fill(new Ellipse2D.Double(cx - 22, cy - 22, 44, 44));
            g.setColor(Color.WHITE);
            g.setStroke(new BasicStroke(2.6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            double s = left ? -1 : 1;
            g.draw(new java.awt.geom.Line2D.Double(cx - 4 * s, cy - 9, cx + 5 * s, cy));
            g.draw(new java.awt.geom.Line2D.Double(cx + 5 * s, cy, cx - 4 * s, cy + 9));
            g.dispose();
        }
    }

    /** picture: fit, wheel = zoom around the cursor, drag = pan, double click = zoom in / back */
    static class ImagePane extends JComponent {
        volatile java.awt.image.BufferedImage img;
        double zoom = 1, ox, oy;
        String msg = "";
        boolean dragging;
        Point last;
        int gen;

        ImagePane() {
            setOpaque(true);
            java.awt.event.MouseAdapter ma = new java.awt.event.MouseAdapter() {
                public void mousePressed(java.awt.event.MouseEvent e) {
                    last = e.getPoint();
                }

                public void mouseDragged(java.awt.event.MouseEvent e) {
                    if (zoom <= 1 || last == null) return;
                    dragging = true;
                    ox += e.getX() - last.x;
                    oy += e.getY() - last.y;
                    last = e.getPoint();
                    clampPan();
                    repaint();
                }

                public void mouseReleased(java.awt.event.MouseEvent e) {
                    dragging = false;
                    repaint();
                }

                public void mouseClicked(java.awt.event.MouseEvent e) {
                    if (e.getClickCount() == 2) zoomAt(e.getPoint(), zoom > 1 ? 1 : 2.5);
                }

                public void mouseWheelMoved(java.awt.event.MouseWheelEvent e) {
                    zoomAt(e.getPoint(), zoom * Math.pow(1.2, -e.getPreciseWheelRotation()));
                }
            };
            addMouseListener(ma);
            addMouseMotionListener(ma);
            addMouseWheelListener(ma);
        }

        void load(File f) {
            final int g = ++gen;
            img = null;
            msg = "Loading...";
            zoom = 1;
            ox = oy = 0;
            repaint();
            VIEW_EXEC.execute(() -> {
                java.awt.image.BufferedImage im = readFit(f, 3000);
                SwingUtilities.invokeLater(() -> {
                    if (g != gen) return;
                    img = im;
                    msg = im == null ? "Can't preview this picture" : "";
                    repaint();
                });
            });
        }

        double fit() {
            java.awt.image.BufferedImage im = img;
            if (im == null) return 1;
            return Math.min(Math.min((double) getWidth() / im.getWidth(), (double) getHeight() / im.getHeight()), 2.0);
        }

        void clampPan() {
            java.awt.image.BufferedImage im = img;
            if (im == null) return;
            double s = fit() * zoom;
            double mx = Math.max(0, (im.getWidth() * s - getWidth()) / 2), my = Math.max(0, (im.getHeight() * s - getHeight()) / 2);
            ox = Math.max(-mx, Math.min(mx, ox));
            oy = Math.max(-my, Math.min(my, oy));
        }

        void zoomAt(Point p, double nz) {
            nz = Math.max(1, Math.min(8, nz));
            double f = nz / zoom;
            double cx = getWidth() / 2.0 + ox, cy = getHeight() / 2.0 + oy;
            ox = p.x - (p.x - cx) * f - getWidth() / 2.0;
            oy = p.y - (p.y - cy) * f - getHeight() / 2.0;
            zoom = nz;
            if (zoom <= 1.001) ox = oy = 0;
            clampPan();
            repaint();
        }

        protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            g.setColor(Color.BLACK);
            g.fillRect(0, 0, getWidth(), getHeight());
            java.awt.image.BufferedImage im = img;
            if (im == null) {
                g.setColor(new Color(255, 255, 255, 170));
                g.setFont(fontM(15));
                FontMetrics fm = g.getFontMetrics();
                g.drawString(msg, (getWidth() - fm.stringWidth(msg)) / 2, getHeight() / 2);
            } else {
                double s = fit() * zoom;
                int dw = (int) Math.round(im.getWidth() * s), dh = (int) Math.round(im.getHeight() * s);
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, dragging ? RenderingHints.VALUE_INTERPOLATION_BILINEAR : RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                g.drawImage(im, (int) Math.round(getWidth() / 2.0 + ox - dw / 2.0), (int) Math.round(getHeight() / 2.0 + oy - dh / 2.0), dw, dh, null);
            }
            g.dispose();
        }
    }

    /** video: frame + big play badge + controls (play / pause, time, seek, mute). Needs ffmpeg, else "open in system player". */
    static class VideoPane extends JPanel {
        FfPlayer pl;
        File file;
        volatile java.awt.image.BufferedImage frame, poster;
        boolean loading, seeking;
        double dragPos;
        int gen;
        final JPanel fallback = new JPanel();
        final JLabel fbMsg = new JLabel("", SwingConstants.CENTER), fbHint = new JLabel("", SwingConstants.CENTER);
        final JComponent screen, ctl;
        final javax.swing.Timer tick;

        VideoPane() {
            super(new BorderLayout());
            setBackground(Color.BLACK);
            screen = new JPanel(new GridBagLayout()) {
                protected void paintComponent(Graphics g0) {
                    Graphics2D g = (Graphics2D) g0.create();
                    aa(g);
                    g.setColor(Color.BLACK);
                    g.fillRect(0, 0, getWidth(), getHeight());
                    java.awt.image.BufferedImage im = frame != null ? frame : poster;
                    if (im != null) {
                        double sc = Math.min((double) getWidth() / im.getWidth(), (double) getHeight() / im.getHeight());
                        int dw = (int) Math.round(im.getWidth() * sc), dh = (int) Math.round(im.getHeight() * sc);
                        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                        g.drawImage(im, (getWidth() - dw) / 2, (getHeight() - dh) / 2, dw, dh, null);
                    }
                    boolean showBadge = pl != null && (pl.paused || pl.ended) && !seeking;
                    if (showBadge) {
                        double cx = getWidth() / 2.0, cy = getHeight() / 2.0;
                        g.setColor(new Color(0, 0, 0, 130));
                        g.fill(new Ellipse2D.Double(cx - 34, cy - 34, 68, 68));
                        Path2D.Double tri = new Path2D.Double();
                        tri.moveTo(cx - 10, cy - 16);
                        tri.lineTo(cx + 18, cy);
                        tri.lineTo(cx - 10, cy + 16);
                        tri.closePath();
                        g.setColor(Color.WHITE);
                        g.fill(tri);
                    } else if (loading && im == null) {
                        g.setColor(new Color(255, 255, 255, 170));
                        g.setFont(fontM(15));
                        g.drawString("Loading...", getWidth() / 2 - 34, getHeight() / 2);
                    }
                    g.dispose();
                }
            };
            ((JPanel) screen).setOpaque(true);
            fallback.setOpaque(false);
            fallback.setLayout(new BoxLayout(fallback, BoxLayout.Y_AXIS));
            fbMsg.setFont(fontM(17));
            fbMsg.setForeground(Color.WHITE);
            fbMsg.setAlignmentX(0.5f);
            fbHint.setFont(sysFont(Font.PLAIN, 13));
            fbHint.setForeground(new Color(255, 255, 255, 170));
            fbHint.setAlignmentX(0.5f);
            PillBtn open = new PillBtn("Open in system player", 1);
            open.setAlignmentX(0.5f);
            open.addActionListener(e -> {
                try {
                    Desktop.getDesktop().open(file);
                } catch (Exception ex) {
                    info("Open", "Couldn't open this.");
                }
            });
            fallback.add(fbMsg);
            fallback.add(Box.createVerticalStrut(6));
            fallback.add(fbHint);
            fallback.add(Box.createVerticalStrut(16));
            fallback.add(open);
            fallback.setVisible(false);
            ((JPanel) screen).add(fallback);
            screen.addMouseListener(new java.awt.event.MouseAdapter() {
                public void mouseClicked(java.awt.event.MouseEvent e) {
                    if (SwingUtilities.isLeftMouseButton(e)) togglePlay();
                }
            });
            ctl = new JComponent() {
                {
                    setPreferredSize(new Dimension(100, 62));
                    java.awt.event.MouseAdapter ma = new java.awt.event.MouseAdapter() {
                        public void mousePressed(java.awt.event.MouseEvent e) {
                            if (pl == null) return;
                            if (e.getX() < 56) {
                                togglePlay();
                            } else if (e.getX() > getWidth() - 56) {
                                pl.muted = !pl.muted;
                                repaint();
                            } else if (inTrack(e.getX(), e.getY()) && pl.info.dur > 0) {
                                seeking = true;
                                dragPos = posAt(e.getX());
                                repaint();
                            }
                        }

                        public void mouseDragged(java.awt.event.MouseEvent e) {
                            if (!seeking) return;
                            dragPos = posAt(e.getX());
                            repaint();
                        }

                        public void mouseReleased(java.awt.event.MouseEvent e) {
                            if (!seeking) return;
                            seeking = false;
                            if (pl != null) pl.seek(dragPos);
                            screen.repaint();
                            repaint();
                        }
                    };
                    addMouseListener(ma);
                    addMouseMotionListener(ma);
                }

                int tl() {
                    return 150;
                }

                int tr() {
                    return getWidth() - 70;
                }

                boolean inTrack(int x, int y) {
                    return x >= tl() - 8 && x <= tr() + 8 && Math.abs(y - getHeight() / 2) < 16;
                }

                double posAt(int x) {
                    double f = Math.max(0, Math.min(1, (double) (x - tl()) / Math.max(1, tr() - tl())));
                    return f * pl.info.dur;
                }

                protected void paintComponent(Graphics g0) {
                    Graphics2D g = (Graphics2D) g0.create();
                    aa(g);
                    g.setColor(new Color(0x101012));
                    g.fillRect(0, 0, getWidth(), getHeight());
                    double cy = getHeight() / 2.0;
                    boolean playing = pl != null && !pl.paused && !pl.ended;
                    g.setColor(Color.WHITE);
                    if (playing) {
                        g.fill(new RoundRectangle2D.Double(19, cy - 9, 5, 18, 2, 2));
                        g.fill(new RoundRectangle2D.Double(29, cy - 9, 5, 18, 2, 2));
                    } else {
                        Path2D.Double tri = new Path2D.Double();
                        tri.moveTo(20, cy - 10);
                        tri.lineTo(36, cy);
                        tri.lineTo(20, cy + 10);
                        tri.closePath();
                        g.fill(tri);
                    }
                    double cur = pl == null ? 0 : (seeking ? dragPos : pl.pos), dur = pl == null ? 0 : pl.info.dur;
                    g.setFont(sysFont(Font.PLAIN, 13));
                    g.setColor(new Color(255, 255, 255, 210));
                    g.drawString(fmtTime(cur) + (dur > 0 ? " / " + fmtTime(dur) : ""), 56, (int) cy + 5);
                    if (dur > 0) {
                        int l = tl(), r = tr();
                        g.setColor(new Color(255, 255, 255, 60));
                        g.fill(new RoundRectangle2D.Double(l, cy - 2, r - l, 4, 4, 4));
                        double fx = l + (r - l) * Math.max(0, Math.min(1, cur / dur));
                        g.setColor(PRIMARY);
                        g.fill(new RoundRectangle2D.Double(l, cy - 2, fx - l, 4, 4, 4));
                        g.setColor(Color.WHITE);
                        g.fill(new Ellipse2D.Double(fx - 7, cy - 7, 14, 14));
                    }
                    // speaker
                    double sx = getWidth() - 40;
                    g.setColor(Color.WHITE);
                    Path2D.Double sp = new Path2D.Double();
                    sp.moveTo(sx, cy - 4);
                    sp.lineTo(sx + 5, cy - 4);
                    sp.lineTo(sx + 11, cy - 9);
                    sp.lineTo(sx + 11, cy + 9);
                    sp.lineTo(sx + 5, cy + 4);
                    sp.lineTo(sx, cy + 4);
                    sp.closePath();
                    g.fill(sp);
                    g.setStroke(new BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                    if (pl != null && pl.muted) {
                        g.draw(new java.awt.geom.Line2D.Double(sx + 15, cy - 5, sx + 23, cy + 5));
                        g.draw(new java.awt.geom.Line2D.Double(sx + 23, cy - 5, sx + 15, cy + 5));
                    } else {
                        g.draw(new java.awt.geom.Arc2D.Double(sx + 7, cy - 6, 12, 12, -50, 100, java.awt.geom.Arc2D.OPEN));
                    }
                    g.dispose();
                }
            };
            ctl.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            add(screen, BorderLayout.CENTER);
            add(ctl, BorderLayout.SOUTH);
            tick = new javax.swing.Timer(100, e -> ctl.repaint());
        }

        void togglePlay() {
            if (pl == null) return;
            if (pl.paused || pl.ended) pl.resume();
            else pl.pause();
            screen.repaint();
            ctl.repaint();
        }

        void showFallback(String msg, String hint) {
            fbMsg.setText(msg);
            fbHint.setText(hint);
            fallback.setVisible(true);
            ctl.setVisible(false);
            screen.revalidate();
            screen.repaint();
        }

        void open(File f) {
            stop();
            file = f;
            frame = null;
            poster = null;
            loading = true;
            seeking = false;
            fallback.setVisible(false);
            ctl.setVisible(true);
            final int g = ++gen;
            VIEW_EXEC.execute(() -> {
                java.awt.image.BufferedImage ps = mediaThumb(f, 360);
                String bin = Ff.find();
                Ff.Info in = bin == null ? null : Ff.probe(f);
                SwingUtilities.invokeLater(() -> {
                    if (g != gen) return;
                    loading = false;
                    poster = ps;
                    if (bin == null) {
                        showFallback("In-app playback needs ffmpeg",
                                "Put ffmpeg" + (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win") ? ".exe" : "") + " next to QuickChatDesktop.jar (or install it) and reopen.");
                        return;
                    }
                    if (in == null || in.w <= 0) {
                        showFallback("Can't play this video here", "Try the system player.");
                        return;
                    }
                    pl = new FfPlayer(f, in, im -> {
                        frame = im;
                        screen.repaint();
                    }, () -> {
                        screen.repaint();
                        ctl.repaint();
                    }, () -> {
                        if (g == gen) showFallback("Can't play this video here", "Try the system player.");
                    });
                    pl.start(0, false);
                    tick.start();
                });
            });
            screen.repaint();
        }

        void stop() {
            gen++;
            tick.stop();
            if (pl != null) pl.close();
            pl = null;
        }
    }

    static class Viewer extends JPanel {
        final List<File> files;
        int idx;
        final JLabel title = new JLabel(), sub = new JLabel();
        final ImagePane imgPane = new ImagePane();
        final VideoPane vidPane = new VideoPane();
        final JPanel cards = new JPanel(new CardLayout());
        final NavBtn prev, next;
        float fadeK = 0f;
        javax.swing.Timer fade;

        Viewer(List<File> files, int idx) {
            super(new BorderLayout());
            this.files = files;
            setBackground(Color.BLACK);
            setFocusable(true);
            JPanel bar = new JPanel(new BorderLayout(12, 0));
            bar.setBackground(SIDEBAR);
            bar.setBorder(headerBorder());
            bar.setPreferredSize(new Dimension(100, 64));
            CircleBtn back = new CircleBtn(12);
            back.setToolTipText("Back (Esc)");
            back.addActionListener(e -> closeViewer());
            title.setFont(fontM(18));
            title.setForeground(TEXT);
            sub.setFont(sysFont(Font.PLAIN, 12));
            sub.setForeground(SUBTLE);
            JPanel tt = new JPanel(new GridLayout(2, 1));
            tt.setOpaque(false);
            tt.add(title);
            tt.add(sub);
            PillBtn ext = new PillBtn("Open externally", 0);
            ext.addActionListener(e -> {
                try {
                    Desktop.getDesktop().open(Viewer.this.files.get(Viewer.this.idx));
                } catch (Exception ex) {
                    info("Open", "Couldn't open this.");
                }
            });
            bar.add(back, BorderLayout.WEST);
            bar.add(tt, BorderLayout.CENTER);
            bar.add(ext, BorderLayout.EAST);
            cards.setBackground(Color.BLACK);
            cards.add(imgPane, "img");
            cards.add(vidPane, "vid");
            JPanel stage = new JPanel(new BorderLayout());
            stage.setBackground(Color.BLACK);
            prev = new NavBtn(true, () -> go(-1));
            next = new NavBtn(false, () -> go(1));
            JPanel wl = new JPanel(new GridBagLayout()), wr = new JPanel(new GridBagLayout());
            wl.setBackground(Color.BLACK);
            wr.setBackground(Color.BLACK);
            wl.add(prev);
            wr.add(next);
            stage.add(wl, BorderLayout.WEST);
            stage.add(wr, BorderLayout.EAST);
            stage.add(cards, BorderLayout.CENTER);
            add(bar, BorderLayout.NORTH);
            add(stage, BorderLayout.CENTER);
            bindKey(this, "LEFT", () -> go(-1));
            bindKey(this, "RIGHT", () -> go(1));
            bindKey(this, "SPACE", () -> {
                if (isVidName(Viewer.this.files.get(Viewer.this.idx).getName())) vidPane.togglePlay();
            });
            show(idx);
            fadeK = 0f;
            fade = new javax.swing.Timer(15, e -> {
                fadeK += 0.1f;
                if (fadeK >= 1f) {
                    fadeK = 1f;
                    fade.stop();
                }
                repaint();
            });
            fade.start();
        }

        static void bindKey(JComponent c, String key, Runnable r) {
            c.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(key), "v-" + key);
            c.getActionMap().put("v-" + key, new AbstractAction() {
                public void actionPerformed(java.awt.event.ActionEvent e) {
                    r.run();
                }
            });
        }

        void go(int d) {
            int n = idx + d;
            if (n < 0 || n >= files.size()) return;
            show(n);
        }

        void show(int i) {
            idx = i;
            File f = files.get(i);
            title.setText(f.getName());
            sub.setText((i + 1) + " / " + files.size() + "   " + humanSize(f.length()));
            prev.setVisible(files.size() > 1 && i > 0);
            next.setVisible(files.size() > 1 && i < files.size() - 1);
            prev.getParent().setPreferredSize(new Dimension(files.size() > 1 ? 72 : 0, 10));
            next.getParent().setPreferredSize(new Dimension(files.size() > 1 ? 72 : 0, 10));
            CardLayout cl = (CardLayout) cards.getLayout();
            if (isVidName(f.getName())) {
                imgPane.gen++;
                cl.show(cards, "vid");
                vidPane.open(f);
            } else {
                vidPane.stop();
                cl.show(cards, "img");
                imgPane.load(f);
            }
            revalidate();
            repaint();
        }

        void dispose() {
            if (fade != null) fade.stop();
            vidPane.stop();
            imgPane.gen++;
        }

        public void paint(Graphics g0) {
            if (fadeK >= 1f) {
                super.paint(g0);
                return;
            }
            Graphics2D g = (Graphics2D) g0.create();
            g.setComposite(AlphaComposite.SrcOver.derive(Math.max(0.05f, ease(fadeK))));
            super.paint(g);
            g.dispose();
        }
    }

    // ---------------- drag & drop: a drop zone grows out of the message box while files are dragged over the window
    static DropOverlay dropOverlay;
    static JComponent dropFrom;
    static javax.swing.Timer dropHideTimer;

    static Rectangle rectIn(Component c, Container anc) {
        int x = 0, y = 0;
        for (Component k = c; k != null && k != anc; k = k.getParent()) {
            x += k.getX();
            y += k.getY();
        }
        return new Rectangle(x, y, c.getWidth(), c.getHeight());
    }

    static class DropOverlay extends JComponent {
        float p, target;
        javax.swing.Timer timer;
        long lastNs;
        java.awt.image.BufferedImage snap;   // frozen picture of the window: fading it is cheap, the real UI is not repainted per frame

        static final float OPEN_MS = 130f, CLOSE_MS = 100f;

        DropOverlay() {
            setOpaque(false);
            setVisible(false);
        }

        /** never steals mouse / drag events from what is below it */
        public boolean contains(int x, int y) {
            return false;
        }

        void grab(Container lp) {
            snap = null;
            try {
                int w = lp.getWidth(), h = lp.getHeight();
                double sc = 1.0;
                GraphicsConfiguration gc = lp.getGraphicsConfiguration();
                if (gc != null) sc = Math.max(1.0, gc.getDefaultTransform().getScaleX());
                java.awt.image.BufferedImage im = new java.awt.image.BufferedImage(Math.max(1, (int) (w * sc)), Math.max(1, (int) (h * sc)), java.awt.image.BufferedImage.TYPE_INT_RGB);
                Graphics2D g = im.createGraphics();
                g.scale(sc, sc);
                lp.paint(g);                       // overlay is still hidden here, so it is not in the picture
                g.dispose();
                snap = im;
            } catch (Throwable ex) {
                snap = null;
            }
            setOpaque(snap != null);               // opaque = Swing does not repaint the heavy UI below
        }

        void zone(boolean on) {
            target = on ? 1f : 0f;
            Container lp = getParent();
            if (on && lp != null) {
                if (!isVisible() || snap == null) {
                    setVisible(false);
                    grab(lp);
                }
                setBounds(0, 0, lp.getWidth(), lp.getHeight());
                setVisible(true);
            }
            if (timer != null && timer.isRunning()) return;
            lastNs = System.nanoTime();
            timer = new javax.swing.Timer(10, e -> {
                long now = System.nanoTime();
                float dtMs = Math.min(40f, (now - lastNs) / 1_000_000f);
                lastNs = now;
                float step = dtMs / (target > p ? OPEN_MS : CLOSE_MS);
                if (Math.abs(target - p) <= step) p = target;
                else p += Math.signum(target - p) * step;
                repaint();
                if (p == target) {                 // settled: no more timer, no more repaints = no lag while dragging around
                    timer.stop();
                    if (target == 0f) {
                        setVisible(false);
                        snap = null;
                    }
                }
            });
            timer.start();
        }

        Rectangle toRect() {
            Container lp = getParent();
            Rectangle r = centerHost != null && lp != null ? rectIn(centerHost, lp) : new Rectangle(0, 0, getWidth(), getHeight());
            r.grow(-14, -14);
            return r;
        }

        protected void paintComponent(Graphics g0) {
            if (p <= 0.001f) {
                if (snap != null) g0.drawImage(snap, 0, 0, getWidth(), getHeight(), null);
                return;
            }
            float e = 1f - (1f - p) * (1f - p) * (1f - p);   // ease-out: quick start, soft landing
            Graphics2D g = (Graphics2D) g0.create();
            if (snap != null) g.drawImage(snap, 0, 0, getWidth(), getHeight(), null);
            aa(g);
            g.setColor(new Color(0, 0, 0, (int) (95 * e)));                  // dim the whole window
            g.fillRect(0, 0, getWidth(), getHeight());
            Rectangle t = toRect();
            double k = 0.975 + 0.025 * e;                                    // tiny "settle" zoom, no slide / grow
            double w = t.width * k, h = t.height * k;
            double x = t.x + (t.width - w) / 2, y = t.y + (t.height - h) / 2;
            double arc = 40;
            g.setColor(alpha(PCONT, (int) (240 * e)));
            g.fill(new RoundRectangle2D.Double(x, y, w, h, arc, arc));
            g.setStroke(new BasicStroke(2.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 10f, new float[]{10f, 9f}, 0f));
            g.setColor(alpha(PRIMARY, (int) (255 * e)));
            double in = 12;
            g.draw(new RoundRectangle2D.Double(x + in, y + in, Math.max(1, w - 2 * in), Math.max(1, h - 2 * in), arc - 2 * in + 8, arc - 2 * in + 8));
            boolean ok = connected;
            double cx = x + w / 2, cy = y + h / 2 - 26;
            g.setColor(alpha(PRIMARY, (int) (255 * e)));
            g.fill(new Ellipse2D.Double(cx - 38, cy - 38, 76, 76));
            g.setStroke(new BasicStroke(3.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.setColor(alpha(ONPRIM, (int) (255 * e)));
            g.draw(new java.awt.geom.Line2D.Double(cx, cy + 6, cx, cy - 15));
            g.draw(new java.awt.geom.Line2D.Double(cx - 10, cy - 5, cx, cy - 15));
            g.draw(new java.awt.geom.Line2D.Double(cx + 10, cy - 5, cx, cy - 15));
            Path2D.Double tray = new Path2D.Double();
            tray.moveTo(cx - 14, cy + 6);
            tray.lineTo(cx - 14, cy + 15);
            tray.lineTo(cx + 14, cy + 15);
            tray.lineTo(cx + 14, cy + 6);
            g.draw(tray);
            String title = ok ? "Drop files to send" : "Connect to a device first";
            String sub = ok ? "to " + (peerName == null || peerName.isEmpty() ? "this chat" : peerName)
                    : "Then drag the files here again";
            g.setFont(fontFor(Font.PLAIN, 24, title));
            g.setColor(alpha(TEXT, (int) (255 * e)));
            FontMetrics fm = g.getFontMetrics();
            int ty = (int) (cy + 78);
            g.drawString(title, (int) (cx - fm.stringWidth(title) / 2.0), ty);
            g.setFont(fontFor(Font.PLAIN, 15, sub));
            g.setColor(alpha(SUBTLE, (int) (255 * e)));
            fm = g.getFontMetrics();
            g.drawString(sub, (int) (cx - fm.stringWidth(sub) / 2.0), ty + 28);
            g.dispose();
        }
    }

    static void dropEnter() {
        if (dropHideTimer != null) dropHideTimer.stop();
        if (dropOverlay != null) dropOverlay.zone(true);
    }

    static final java.awt.dnd.DropTargetListener DROP_L = new java.awt.dnd.DropTargetListener() {
        boolean files(java.awt.dnd.DropTargetDragEvent e) {
            return e.isDataFlavorSupported(DataFlavor.javaFileListFlavor);
        }

        public void dragEnter(java.awt.dnd.DropTargetDragEvent e) {
            if (files(e)) {
                dropEnter();
                e.acceptDrag(java.awt.dnd.DnDConstants.ACTION_COPY);
            } else if (e.isDataFlavorSupported(DataFlavor.stringFlavor)) {
                e.acceptDrag(java.awt.dnd.DnDConstants.ACTION_COPY);
            } else {
                e.rejectDrag();
            }
        }

        public void dragOver(java.awt.dnd.DropTargetDragEvent e) {
            if (files(e)) {
                if (dropOverlay != null && (dropOverlay.target < 1f || (dropHideTimer != null && dropHideTimer.isRunning()))) dropEnter();
                e.acceptDrag(java.awt.dnd.DnDConstants.ACTION_COPY);
            }
        }

        public void dropActionChanged(java.awt.dnd.DropTargetDragEvent e) {
        }

        public void dragExit(java.awt.dnd.DropTargetEvent e) {
            // moving between two components fires exit + enter: wait a moment before closing the zone
            if (dropHideTimer != null) dropHideTimer.stop();
            dropHideTimer = new javax.swing.Timer(60, ev -> {
                if (dropOverlay != null) dropOverlay.zone(false);
            });
            dropHideTimer.setRepeats(false);
            dropHideTimer.start();
        }

        @SuppressWarnings("unchecked")
        public void drop(java.awt.dnd.DropTargetDropEvent e) {
            if (dropHideTimer != null) dropHideTimer.stop();
            if (dropOverlay != null) dropOverlay.zone(false);
            try {
                java.awt.datatransfer.Transferable t = e.getTransferable();
                if (t.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                    e.acceptDrop(java.awt.dnd.DnDConstants.ACTION_COPY);
                    List<File> l = (List<File>) t.getTransferData(DataFlavor.javaFileListFlavor);
                    e.dropComplete(true);
                    sendFiles(l);                      // folders in the list go as folders
                } else if (t.isDataFlavorSupported(DataFlavor.stringFlavor)) {
                    e.acceptDrop(java.awt.dnd.DnDConstants.ACTION_COPY);
                    String s = (String) t.getTransferData(DataFlavor.stringFlavor);
                    if (input != null) {
                        input.replaceSelection(s);
                        input.requestFocusInWindow();
                    }
                    e.dropComplete(true);
                } else {
                    e.rejectDrop();
                }
            } catch (Exception ex) {
                try {
                    e.dropComplete(false);
                } catch (Exception ignored) {
                }
            }
        }
    };

    static void installDrop(Component c) {
        c.setDropTarget(new java.awt.dnd.DropTarget(c, java.awt.dnd.DnDConstants.ACTION_COPY, DROP_L, true));
        if (c instanceof Container) for (Component k : ((Container) c).getComponents()) installDrop(k);
    }

    // ---------------- chat list selection mode (right click on a chat in the sidebar)
    static final Set<String> pinned = new LinkedHashSet<>();
    static final Map<String, String> nicks = new HashMap<>();
    static final LinkedHashSet<String> chatSel = new LinkedHashSet<>();
    static final Map<String, Float> chatSelK = new HashMap<>();
    static float chatSelP = 0f;
    static javax.swing.Timer chatSelTimer;
    static Fader chatFader;
    static JLabel chatSelCount;
    static CircleBtn chatSelClose, chatSelPin, chatSelUnpin, chatSelEdit, chatSelDel;

    static File pinnedFile() {
        return new File(System.getProperty("user.home"), ".quickchat-desktop" + File.separator + "pinned.txt");
    }

    static File nicksFile() {
        return new File(System.getProperty("user.home"), ".quickchat-desktop" + File.separator + "nicknames.txt");
    }

    static void loadChatPrefs() {
        try {
            if (pinnedFile().exists())
                for (String l : Files.readAllLines(pinnedFile().toPath(), StandardCharsets.UTF_8))
                    if (!l.trim().isEmpty()) pinned.add(l.trim());
            if (nicksFile().exists())
                for (String l : Files.readAllLines(nicksFile().toPath(), StandardCharsets.UTF_8)) {
                    String[] a = l.split("\t", 2);
                    if (a.length == 2 && !a[1].isEmpty()) nicks.put(a[0], hUnesc(a[1]));
                }
        } catch (Exception ignored) {
        }
    }

    static void savePinned() {
        try {
            HDIR.mkdirs();
            Files.write(pinnedFile().toPath(), String.join("\n", pinned).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    static void saveNicks() {
        try {
            HDIR.mkdirs();
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, String> e : nicks.entrySet()) sb.append(e.getKey()).append('\t').append(hEsc(e.getValue())).append('\n');
            Files.write(nicksFile().toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    static String nickOr(String id, String name) {
        String n = nicks.get(id);
        return n == null || n.isEmpty() ? name : n;
    }

    static boolean chatSelMode() {
        return !chatSel.isEmpty();
    }

    static void toggleChatSel(String id) {
        if (!chatSel.remove(id)) chatSel.add(id);
        updateChatSelUi();
    }

    static void clearChatSel() {
        if (chatSel.isEmpty()) return;
        chatSel.clear();
        updateChatSelUi();
    }

    static void updateChatSelUi() {
        boolean on = chatSelMode();
        if (chatSelCount != null && on) chatSelCount.setText(chatSel.size() + " selected");
        if (chatSelPin != null && on) {
            int pn = 0;
            for (String id : chatSel) if (pinned.contains(id)) pn++;
            chatSelPin.setVisible(pn == 0);                       // none pinned: Pin
            chatSelUnpin.setVisible(pn == chatSel.size());        // all pinned: Unpin (mixed: neither, like the phone)
            chatSelEdit.setVisible(chatSel.size() == 1);          // rename only one chat
            if (chatSelDel.getParent() != null) chatSelDel.getParent().revalidate();
        }
        if (chatSelTimer != null && chatSelTimer.isRunning()) return;
        chatSelTimer = new javax.swing.Timer(15, e -> {
            boolean busy = false;
            for (String id : chatSel) chatSelK.putIfAbsent(id, 0f);
            for (Iterator<Map.Entry<String, Float>> it = chatSelK.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, Float> en = it.next();
                float t = chatSel.contains(en.getKey()) ? 1f : 0f, v = en.getValue();
                if (v != t) {
                    v += Math.signum(t - v) * 0.14f;
                    if (Math.abs(t - v) < 0.14f) v = t;
                    en.setValue(v);
                    busy = true;
                } else if (t == 0f) {
                    it.remove();
                }
            }
            float tgt = chatSelMode() ? 1f : 0f;
            if (chatSelP != tgt) {
                chatSelP += Math.signum(tgt - chatSelP) * 0.09f;
                if (Math.abs(tgt - chatSelP) < 0.09f) chatSelP = tgt;
                busy = true;
                float p = chatSelP;
                if (chatFader != null) chatFader.setP(p);
                float k1 = ease(p), k2 = ease((p - 0.2f) / 0.8f), k3 = ease((p - 0.35f) / 0.65f);
                if (chatSelClose != null) {
                    chatSelClose.k = k1;
                    chatSelPin.k = k2;
                    chatSelUnpin.k = k2;
                    chatSelEdit.k = k2;
                    chatSelDel.k = k3;
                }
            }
            deviceList.repaint();
            if (!busy) chatSelTimer.stop();
        });
        chatSelTimer.start();
    }

    static void pinSelectedChats() {
        List<String> ids = new ArrayList<>(chatSel);
        boolean allPinned = !ids.isEmpty() && pinned.containsAll(ids);
        if (allPinned) pinned.removeAll(ids);
        else pinned.addAll(ids);
        savePinned();
        clearChatSel();
        refreshDevices();
    }

    static void renameSelectedChat() {
        if (chatSel.size() != 1) return;
        final String id = chatSel.iterator().next();
        String cur = id;
        for (int i = 0; i < listModel.size(); i++) if (listModel.get(i).id.equals(id)) cur = listModel.get(i).name;
        clearChatSel();
        QcDialog d = new QcDialog(frame, "Rename", 312);
        JTextField f = plainField("Name");
        f.setText(cur);
        f.setBorder(BorderFactory.createEmptyBorder(14, 16, 14, 16));
        JPanel box = new JPanel(new BorderLayout()) {
            protected void paintComponent(Graphics g0) {
                Graphics2D g = (Graphics2D) g0.create();
                aa(g);
                g.setColor(HIGHEST);
                g.fillRoundRect(0, 0, getWidth(), getHeight(), 28, 28);
                g.dispose();
            }
        };
        box.setOpaque(false);
        box.add(f);
        d.content.add(box, BorderLayout.CENTER);
        PillBtn c = new PillBtn("Cancel", 0), o = new PillBtn("Save", 0);
        c.addActionListener(e -> d.dispose());
        Runnable save = () -> {
            String n = f.getText().trim();
            if (n.isEmpty()) nicks.remove(id);
            else nicks.put(id, n);
            saveNicks();
            d.dispose();
            refreshDevices();
            if (id.equals(peerId)) {
                for (int i = 0; i < listModel.size(); i++) if (listModel.get(i).id.equals(id)) peerName = listModel.get(i).name;
                updateHeader(connected);
            }
        };
        o.addActionListener(e -> save.run());
        f.addActionListener(e -> save.run());
        d.buttons.add(c);
        d.buttons.add(o);
        d.open(0);
    }

    /** files this chat received (saved inside ~/Downloads/QuickChat) are deleted from the disk */
    static void deleteReceivedFiles(String id) {
        try {
            File hf = histFile(id);
            if (!hf.exists()) return;
            for (String l : Files.readAllLines(hf.toPath(), StandardCharsets.UTF_8)) {
                String[] a = l.split("\t", -1);
                if (a.length < 5 || !a[0].equals("F") || !a[1].equals("0")) continue;
                File f = new File(hUnesc(a[4]));
                if (insideSaveDir(f)) deleteRecursive(f);
            }
        } catch (Exception ignored) {
        }
    }

    static void deleteSelectedChats() {
        final List<String> ids = new ArrayList<>(chatSel);
        if (ids.isEmpty()) return;
        if (!confirm(ids.size() == 1 ? "Delete chat?" : "Delete " + ids.size() + " chats?",
                "Messages are removed from this PC only.", "Delete", "Cancel")) return;
        boolean files = confirm("Delete received files too?",
                "Files received in " + (ids.size() == 1 ? "this chat" : "these chats") + " will also be deleted from this PC's storage.",
                "Delete files", "Keep files");
        clearChatSel();
        for (String id : ids) {
            if (files) deleteReceivedFiles(id);
            boolean cur = id.equals(peerId);
            if (cur) clearChat();
            try {
                Files.deleteIfExists(histFile(id).toPath());
                Files.deleteIfExists(nameFile(id).toPath());
            } catch (Exception ignored) {
            }
            pinned.remove(id);
            nicks.remove(id);
            if (cur && !connected) {
                peerId = "";
                peerName = "";
                updateHeader(false);
            }
        }
        savePinned();
        saveNicks();
        refreshDevices();
    }

    // ---------------- chat history
    static volatile String peerId = "";
    static final ThreadLocal<Boolean> LOADING = ThreadLocal.withInitial(() -> false);
    static final ThreadLocal<Long> FORCE_T = ThreadLocal.withInitial(() -> 0L);
    static final File HDIR = new File(System.getProperty("user.home"), ".quickchat-desktop" + File.separator + "chats");
    static final File LASTPEER = new File(System.getProperty("user.home"), ".quickchat-desktop" + File.separator + "lastpeer.txt");

    static File histFile(String id) {
        return new File(HDIR, id.replaceAll("[^A-Za-z0-9._-]", "_") + ".log");
    }

    static String hEsc(String s) {
        return s.replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t").replace("\r", "");
    }

    static String hUnesc(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                sb.append(n == 'n' ? '\n' : n == 't' ? '\t' : n);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    static void histAdd(String kind, boolean mine, String a, String b) {
        if (LOADING.get() || peerId.isEmpty()) return;
        try {
            HDIR.mkdirs();
            String line = kind + "\t" + (mine ? 1 : 0) + "\t" + System.currentTimeMillis() + "\t" + hEsc(a) + "\t" + hEsc(b) + "\n";
            Files.write(histFile(peerId).toPath(), line.getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            Files.write(LASTPEER.toPath(), (peerId + "\t" + peerName).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    /** must run on the EDT */
    static void loadHistory(String id) {
        File f = histFile(id);
        if (!f.exists()) return;
        LOADING.set(true);
        try {
            List<String> lines = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
            for (int i = Math.max(0, lines.size() - 300); i < lines.size(); i++) {
                String[] p = lines.get(i).split("\t", -1);
                if (p.length < 5) continue;
                boolean mine = p[1].equals("1");
                FORCE_T.set(Long.parseLong(p[2]));
                String a = hUnesc(p[3]), b = hUnesc(p[4]);
                if (p[0].equals("T")) {
                    Bubble bb = addTextBubble(mine, a, null, null);
                    if (mine) bb.state = 1;
                    bb.refreshMeta();
                } else {
                    File fl = new File(b);
                    Bubble bb = addFileBubble(mine, a, fl.exists() && fl.isFile() ? fl.length() : 0);
                    if (fl.exists()) {
                        bb.done(fl);
                    } else {
                        bb.pb.setVisible(false);
                        bb.fileSub.setText("File not found");
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            LOADING.set(false);
            FORCE_T.set(0L);
        }
    }

    static void resetChatUi() {
        clearSel();
        for (Component c : chatBox.getComponents()) if (c != emptyHint) chatBox.remove(c);
        emptyHint.setVisible(true);
        lastDay = "";
        chatBox.revalidate();
        chatBox.repaint();
    }

    static JPanel sideHost, mainPanel;
    static boolean sideAnimating;

    /**
     * Sidebar open / close. The REAL components move every frame (no bitmaps, no ghosting):
     * - the sidebar content keeps its (user resizable) width and only slides (one child moves, its list is never re-laid out)
     * - the chat side gets one cheap re-layout per frame (text wrapping is cached) and its paint is rectangular-clip only
     * - time based (same speed on any PC), smooth ease-in-out
     */
    static void setSidebar(boolean show, boolean animate) {
        if (sideTimer != null) sideTimer.stop();
        sideAnimating = false;
        sidebarOpen = show;
        final int target = show ? sideW : 0;
        final Container par = sideHost.getParent();
        final int from = sideHost.isVisible() ? sideHost.getWidth() : 0;
        if (!animate || par == null || !par.isShowing() || from == target) {
            sideHost.setPreferredSize(new Dimension(target, 100));
            sideHost.setVisible(show);
            if (par != null) {
                par.revalidate();
                rewrapAll();
            }
            return;
        }
        sideHost.setVisible(true);
        sideAnimating = true;
        final long t0 = System.nanoTime();
        final double dur = 260e6;
        final int[] last = {from};
        sideTimer = new javax.swing.Timer(6, null);
        sideTimer.addActionListener(e -> {
            double k = Math.min(1.0, (System.nanoTime() - t0) / dur);
            double ease = k < 0.5 ? 4 * k * k * k : 1 - Math.pow(-2 * k + 2, 3) / 2;   // easeInOutCubic
            int w = k >= 1.0 ? target : (int) Math.round(from + (target - from) * ease);
            if (w != last[0] || k >= 1.0) {
                last[0] = w;
                sideHost.setPreferredSize(new Dimension(w, 100));
                sideHost.invalidate();             // setPreferredSize alone does NOT invalidate: without this closing never re-laid out
                par.validate();                    // lay out now, paint follows in the same EDT pass
                rewrapAll();                       // re-wraps only when the width moved by 24 px+, cheap otherwise
            }
            if (k >= 1.0) {
                if (!show) sideHost.setVisible(false);
                sideAnimating = false;
                sideTimer.stop();
                par.revalidate();
                par.repaint();
            }
        });
        sideTimer.start();
    }

    static void saveWindow() {
        try {
            Rectangle r = frame.getBounds();
            boolean max = (frame.getExtendedState() & Frame.MAXIMIZED_BOTH) == Frame.MAXIMIZED_BOTH;
            if (!max) Files.write(winFile.toPath(), (r.x + "," + r.y + "," + r.width + "," + r.height).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    static void restoreWindow() {
        try {
            String[] a = new String(Files.readAllBytes(winFile.toPath()), StandardCharsets.UTF_8).trim().split(",");
            Rectangle r = new Rectangle(Integer.parseInt(a[0]), Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]));
            for (GraphicsDevice d : GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices()) {
                if (d.getDefaultConfiguration().getBounds().intersects(r) && r.width >= 560 && r.height >= 440) {
                    frame.setBounds(r);
                    return;
                }
            }
        } catch (Exception ignored) {
        }
        frame.setLocationRelativeTo(null);
    }

    /** cross-fade between light and dark */
    static class Fade extends JComponent {
        java.awt.image.BufferedImage img;
        float a = 1f;

        protected void paintComponent(Graphics g0) {
            if (img == null) return;
            Graphics2D g = (Graphics2D) g0.create();
            g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, Math.max(0f, a)));
            g.drawImage(img, 0, 0, null);
            g.dispose();
        }
    }

    static void setupTray() {
        if (!SystemTray.isSupported()) {
            toTray = false;
            return;
        }
        try {
            PopupMenu pm = new PopupMenu();
            MenuItem show = new MenuItem("Open QuickChat");
            show.addActionListener(e -> showWindow());
            CheckboxMenuItem keep = new CheckboxMenuItem("Keep running in the tray when closed", true);
            keep.addItemListener(e -> toTray = keep.getState());
            MenuItem quit = new MenuItem("Quit");
            quit.addActionListener(e -> System.exit(0));
            pm.add(show);
            pm.add(keep);
            pm.addSeparator();
            pm.add(quit);
            Dimension d = SystemTray.getSystemTray().getTrayIconSize();
            tray = new TrayIcon(appIcon(Math.max(16, d.width)), "QuickChat Desktop", pm);
            tray.setImageAutoSize(true);
            tray.addActionListener(e -> showWindow());
            SystemTray.getSystemTray().add(tray);
        } catch (Exception e) {
            tray = null;
            toTray = false;
        }
    }

    static void showWindow() {
        SwingUtilities.invokeLater(() -> {
            frame.setVisible(true);
            frame.setState(Frame.NORMAL);
            frame.toFront();
            frame.requestFocus();
        });
    }

    /** Windows toast / Linux notification (through the tray icon) when the window is not in front */
    static void notifyUser(String title, String msg) {
        if (frame == null || frame.isActive()) return;
        Toolkit.getDefaultToolkit().beep();
        if (tray != null) tray.displayMessage(title, msg.length() > 140 ? msg.substring(0, 140) + "..." : msg, TrayIcon.MessageType.NONE);
        SwingUtilities.invokeLater(() -> {
            unread++;
            frame.setTitle("(" + unread + ") QuickChat Desktop");
        });
    }

    static void bindKey(JRootPane rp, KeyStroke ks, String name, Runnable r) {
        rp.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ks, name);
        rp.getActionMap().put(name, new AbstractAction() {
            public void actionPerformed(java.awt.event.ActionEvent e) {
                r.run();
            }
        });
    }

    static void sendTyped() {
        String t = input.getText().trim();
        if (t.isEmpty() || !connected) return;
        input.setText("");
        String uid = UUID.randomUUID().toString();
        Bubble b = addTextBubble(true, t, uid, null);
        try {
            sendFrame(F_JSON, json("t", "text", "text", t, "uid", uid).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            b.fail();
            addSystem("Send failed: " + e.getMessage());
        }
    }

    static void updateHeader(boolean c) {
        SwingUtilities.invokeLater(() -> {
            headerAvatar.name = !peerName.isEmpty() ? peerName : "?";
            headerAvatar.photo = peerPhoto(peerId);
            headerAvatar.live = c;
            if (pulseTimer != null) pulseTimer.stop();
            if (c) {
                pulseTimer = new javax.swing.Timer(40, e -> {
                    headerAvatar.phase += 0.025f;
                    if (headerAvatar.phase >= 1f) headerAvatar.phase = 0f;
                    headerAvatarLabel.repaint();
                });
                pulseTimer.start();
            } else {
                headerAvatarLabel.repaint();
            }
            headerName.setText(c ? (peerName.isEmpty() ? "Phone" : peerName) : (peerName.isEmpty() ? "Not connected" : peerName));
            headerStatus.setText(c ? "Online" : (peerId.isEmpty() ? "Select a chat" : idleStatus()));
            headerStatus.setForeground(c ? new Color(0x2E7D32) : SUBTLE);
            updateConnectUi();
            headerName.getParent().getParent().repaint();
        });
    }

    /** progress / connection status is not written into the chat; only real errors are shown */
    static void addLog(String s) {
        String l = s.toLowerCase();
        if (l.startsWith("connected") || l.startsWith("disconnected") || l.startsWith("sending")
                || l.startsWith("sent") || l.startsWith("receiving") || l.startsWith("received")
                || l.startsWith("waiting") || l.startsWith("skipped") || l.startsWith("connect to a device first")) return;
        addSystem(s);
    }

    static void setStatus(String s) {
        SwingUtilities.invokeLater(() -> {
            if (connected) return;
            if (s.equals("Not connected")) {
                headerStatus.setText(peerId.isEmpty() ? "Select a chat" : idleStatus());
                return;
            }
            headerStatus.setText(s);
            headerStatus.setForeground(SUBTLE);
        });
    }

    static void setProgress(int pct, String text) {
        // progress now lives inside each file bubble
    }

    static void setConnectedUi(boolean c) {
        SwingUtilities.invokeLater(() -> {
            refreshDevices();
            btnAttach.setEnabled(c);
            btnSendText.setEnabled(c);
            input.setEnabled(c);
            if (c) {
                connecting = false;
                input.requestFocusInWindow();
            }
            updateConnectUi();
        });
        updateHeader(c);
    }

    static File nameFile(String id) {
        return new File(HDIR, id.replaceAll("[^A-Za-z0-9._-]", "_") + ".name");
    }

    static void saveChatName(String id, String name) {
        try {
            HDIR.mkdirs();
            Files.write(nameFile(id).toPath(), (id + "\n" + name).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    /** last message + time of a saved chat */
    static void fillLast(ChatRow r) {
        try {
            File f = histFile(r.id);
            if (!f.exists()) return;
            List<String> lines = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
            for (int i = lines.size() - 1; i >= 0; i--) {
                String[] p = lines.get(i).split("\t", -1);
                if (p.length < 5) continue;
                r.t = Long.parseLong(p[2]);
                String txt = p[0].equals("T") ? hUnesc(p[3]) : hUnesc(p[3]);
                if (txt.endsWith("/")) txt = txt.substring(0, txt.length() - 1);
                r.last = (p[1].equals("1") ? "You: " : "") + txt.replace('\n', ' ');
                java.util.Calendar a = java.util.Calendar.getInstance(), b = java.util.Calendar.getInstance();
                b.setTimeInMillis(r.t);
                boolean today = a.get(java.util.Calendar.YEAR) == b.get(java.util.Calendar.YEAR)
                        && a.get(java.util.Calendar.DAY_OF_YEAR) == b.get(java.util.Calendar.DAY_OF_YEAR);
                r.time = new java.text.SimpleDateFormat(today ? "HH:mm" : "d MMM", Locale.ENGLISH).format(new Date(r.t));
                return;
            }
        } catch (Exception ignored) {
        }
    }

    static void refreshDevices() {
        long now = System.currentTimeMillis();
        devices.values().removeIf(d -> now - d.seen > 7000);
        Map<String, ChatRow> rows = new LinkedHashMap<>();
        File[] names = HDIR.listFiles((dir0, n) -> n.endsWith(".name"));
        if (names != null) {
            for (File nf : names) {
                try {
                    String[] a = new String(Files.readAllBytes(nf.toPath()), StandardCharsets.UTF_8).split("\n", 2);
                    ChatRow r = new ChatRow();
                    r.id = a[0];
                    r.name = a.length > 1 ? a[1] : a[0];
                    rows.put(r.id, r);
                } catch (Exception ignored) {
                }
            }
        }
        for (Device d : devices.values()) {
            ChatRow r = rows.get(d.id);
            if (r == null) {
                r = new ChatRow();
                r.id = d.id;
                rows.put(r.id, r);
            }
            r.name = d.name;
            r.ip = d.ip;
            r.port = d.port;
            r.online = true;
        }
        if (connected && !peerId.isEmpty()) {
            ChatRow r = rows.get(peerId);
            if (r == null) {
                r = new ChatRow();
                r.id = peerId;
                r.name = peerName;
                rows.put(r.id, r);
            }
            r.online = true;
        }
        List<ChatRow> l = new ArrayList<>(rows.values());
        for (ChatRow r : l) {
            fillLast(r);
            r.pinned = pinned.contains(r.id);
            r.name = nickOr(r.id, r.name);
        }
        l.sort((x, y) -> x.pinned != y.pinned ? (x.pinned ? -1 : 1)
                : Long.compare(y.t, x.t) != 0 ? Long.compare(y.t, x.t) : x.name.compareToIgnoreCase(y.name));
        allRows = l;
        fillModel();
        updateConnectUi();
        if (!chatSel.isEmpty()) {                       // a chat that disappeared leaves the selection
            Set<String> ids = new HashSet<>();
            for (ChatRow r : l) ids.add(r.id);
            if (chatSel.retainAll(ids)) updateChatSelUi();
        }
    }

    /** click on a chat: just opens it (history). It connects only when {@code connect} is true (phone asked + user accepted) or via the Connect button */
    static void openChat(ChatRow r, boolean connect) {
        closeMedia();
        if (r.id.equals(peerId) && connected) return;
        if (!r.id.equals(peerId) || connect) {
            if (connected) disconnect();
            peerId = r.id;
            peerName = r.name;
            resetChatUi();
            loadHistory(r.id);
            updateHeader(false);
            deviceList.repaint();
        }
        updateConnectUi();
        if (connect && r.online && r.ip != null) {
            final ChatRow rr = r;
            javax.swing.Timer t = new javax.swing.Timer(300, e -> startConnect(rr));
            t.setRepeats(false);
            t.start();
        }
    }


    // ---------------------------------------------------------------- shared files (like the phone's MediaActivity)
    static CardLayout centerCards;
    static JPanel centerHost, mediaHost;
    static boolean mediaOpen;
    static final String[] MCATS = {"All", "Photos", "Videos", "Docs", "Audio", "Links", "APKs"};
    static final java.util.regex.Pattern URL_RE = java.util.regex.Pattern.compile("(https?://[^\\s]+|www\\.[^\\s]+)");
    static final Set<String> V_EXT = new HashSet<>(Arrays.asList("mp4", "mkv", "mov", "avi", "webm", "3gp"));
    static final Set<String> A_EXT = new HashSet<>(Arrays.asList("mp3", "m4a", "wav", "ogg", "opus", "flac", "aac"));
    static final ExecutorService THUMBS = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "qc-thumb");
        t.setDaemon(true);
        return t;
    });

    static class MItem {
        int kind;                 // 0 image, 1 video, 2 audio, 3 link, 4 apk, 5 doc
        String title, sub;
        File file;
        long time;
    }

    static int kindOf(String name) {
        if (name.endsWith("/")) return 5;
        String e = ext(new File(name));
        if (IMG_EXT.contains(e) || e.equals("webp") || e.equals("heic")) return 0;
        if (V_EXT.contains(e)) return 1;
        if (A_EXT.contains(e)) return 2;
        if (e.equals("apk") || e.equals("apks") || e.equals("xapk")) return 4;
        return 5;
    }

    static String dayText(long t) {
        java.util.Calendar a = java.util.Calendar.getInstance(), b = java.util.Calendar.getInstance();
        b.setTimeInMillis(t);
        boolean today = a.get(java.util.Calendar.YEAR) == b.get(java.util.Calendar.YEAR)
                && a.get(java.util.Calendar.DAY_OF_YEAR) == b.get(java.util.Calendar.DAY_OF_YEAR);
        return today ? "Today" : new java.text.SimpleDateFormat("d MMM yyyy", Locale.ENGLISH).format(new Date(t));
    }

    static List<MItem> readMedia(String id) {
        List<MItem> out = new ArrayList<>();
        try {
            File f = histFile(id);
            if (!f.exists()) return out;
            for (String ln : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                String[] p = ln.split("\t", -1);
                if (p.length < 5) continue;
                long t = Long.parseLong(p[2]);
                if (p[0].equals("T")) {
                    java.util.regex.Matcher m = URL_RE.matcher(hUnesc(p[3]));
                    while (m.find()) {
                        MItem it = new MItem();
                        it.kind = 3;
                        it.title = m.group();
                        it.sub = dayText(t);
                        it.time = t;
                        out.add(it);
                    }
                } else {
                    File fl = new File(hUnesc(p[4]));
                    if (!fl.exists()) continue;
                    MItem it = new MItem();
                    it.title = hUnesc(p[3]);
                    it.kind = kindOf(it.title);
                    it.file = fl;
                    it.sub = (fl.isDirectory() ? "Folder" : humanSize(fl.length())) + "  -  " + dayText(t);
                    it.time = t;
                    out.add(it);
                }
            }
        } catch (Exception ignored) {
        }
        Collections.reverse(out);        // newest first
        return out;
    }

    static java.awt.image.BufferedImage readThumb(File f, int px) {
        try (javax.imageio.stream.ImageInputStream in = javax.imageio.ImageIO.createImageInputStream(f)) {
            Iterator<javax.imageio.ImageReader> it = javax.imageio.ImageIO.getImageReaders(in);
            if (!it.hasNext()) return null;
            javax.imageio.ImageReader r = it.next();
            try {
                r.setInput(in, true, true);
                int w = r.getWidth(0), h = r.getHeight(0);
                javax.imageio.ImageReadParam pr = r.getDefaultReadParam();
                int sub = Math.max(1, Math.min(w, h) / px);
                pr.setSourceSubsampling(sub, sub, 0, 0);
                java.awt.image.BufferedImage b = r.read(0, pr);
                if (b == null) return null;
                int side = Math.min(b.getWidth(), b.getHeight());
                java.awt.image.BufferedImage sq = new java.awt.image.BufferedImage(px, px, java.awt.image.BufferedImage.TYPE_INT_RGB);
                Graphics2D g = sq.createGraphics();
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.drawImage(b, 0, 0, px, px, (b.getWidth() - side) / 2, (b.getHeight() - side) / 2,
                        (b.getWidth() + side) / 2, (b.getHeight() + side) / 2, null);
                g.dispose();
                return sq;
            } finally {
                r.dispose();
            }
        } catch (Throwable e) {
            return null;
        }
    }

    static void openItem(MItem it) {
        if ((it.kind == 0 && IMG_EXT.contains(ext(it.file))) || it.kind == 1) {
            List<File> files = new ArrayList<>();
            int idx = 0;
            for (MItem m : mediaItems) {
                if (!((m.kind == 0 && IMG_EXT.contains(ext(m.file))) || m.kind == 1) || !m.file.exists()) continue;
                if (m == it) idx = files.size();
                files.add(m.file);
            }
            if (!files.isEmpty()) {
                openViewer(files, idx, "media");
                return;
            }
        }
        try {
            if (it.kind == 3) {
                String u = it.title.startsWith("www.") ? "http://" + it.title : it.title;
                Desktop.getDesktop().browse(new URI(u));
            } else {
                Desktop.getDesktop().open(it.file);
            }
        } catch (Exception e) {
            info("Open", "Couldn't open this.");
        }
    }

    /** wrap layout panel that re-flows when the width changes (chips) */
    static class WrapPanel extends JPanel {
        WrapPanel(int hgap, int vgap) {
            super(new WrapLayout(FlowLayout.LEFT, hgap, vgap));
            setOpaque(false);
        }

        public void setBounds(int x, int y, int w, int h) {
            boolean wc = w != getWidth();
            super.setBounds(x, y, w, h);
            if (wc) SwingUtilities.invokeLater(this::revalidate);
        }
    }

    static String catIcon(String c) {
        switch (c) {
            case "Photos": return MI_IMAGE;
            case "Videos": return MI_VIDEOCAM;
            case "Docs": return MI_DESCRIPTION;
            case "Audio": return MI_AUDIO;
            case "Links": return MI_LINK;
            case "APKs": return MI_ANDROID;
            default: return MI_PERM_MEDIA;
        }
    }

    static boolean inCat(MItem i, String c) {
        switch (c) {
            case "Photos": return i.kind == 0;
            case "Videos": return i.kind == 1;
            case "Audio": return i.kind == 2;
            case "Links": return i.kind == 3;
            case "APKs": return i.kind == 4;
            case "Docs": return i.kind == 5;
            default: return true;
        }
    }

    static String dayHeader(long t) {
        java.util.Calendar a = java.util.Calendar.getInstance(), b = java.util.Calendar.getInstance();
        b.setTimeInMillis(t);
        if (a.get(java.util.Calendar.YEAR) == b.get(java.util.Calendar.YEAR)
                && a.get(java.util.Calendar.DAY_OF_YEAR) == b.get(java.util.Calendar.DAY_OF_YEAR)) return "Today";
        a.add(java.util.Calendar.DAY_OF_YEAR, -1);
        if (a.get(java.util.Calendar.YEAR) == b.get(java.util.Calendar.YEAR)
                && a.get(java.util.Calendar.DAY_OF_YEAR) == b.get(java.util.Calendar.DAY_OF_YEAR)) return "Yesterday";
        return new java.text.SimpleDateFormat("d MMMM yyyy", Locale.ENGLISH).format(new Date(t));
    }

    /** photo / video tiles of one day: square, equal size, filled to the full width, rounded 14 px; painted by one component */
    static class MGrid extends JComponent {
        static final int GAP = 6, PADX = 20, MINC = 132;
        final List<MItem> items;
        final Map<MItem, java.awt.image.BufferedImage> imgs = new HashMap<>();
        final Set<MItem> asked = new HashSet<>();
        int hover = -1, lastPrefH = -1;

        MGrid(List<MItem> items) {
            this.items = items;
            setCursor(Cursor.getPredefinedCursor(Cursor.DEFAULT_CURSOR));
            java.awt.event.MouseAdapter ma = new java.awt.event.MouseAdapter() {
                public void mouseMoved(java.awt.event.MouseEvent e) {
                    int ix = at(e.getX(), e.getY());
                    if (ix != hover) {
                        hover = ix;
                        setCursor(Cursor.getPredefinedCursor(ix >= 0 ? Cursor.HAND_CURSOR : Cursor.DEFAULT_CURSOR));
                        repaint();
                    }
                }

                public void mouseExited(java.awt.event.MouseEvent e) {
                    hover = -1;
                    repaint();
                }

                public void mouseClicked(java.awt.event.MouseEvent e) {
                    int ix = at(e.getX(), e.getY());
                    if (ix >= 0 && SwingUtilities.isLeftMouseButton(e)) openItem(MGrid.this.items.get(ix));
                }
            };
            addMouseListener(ma);
            addMouseMotionListener(ma);
        }

        int availW() {
            int w = getWidth();
            if (w <= 0) {
                JViewport vp = (JViewport) SwingUtilities.getAncestorOfClass(JViewport.class, this);
                w = vp != null ? vp.getWidth() : 600;
            }
            return Math.max(1, w);
        }

        int cols(int w) {
            return Math.max(3, (w - 2 * PADX + GAP) / (MINC + GAP));
        }

        int cell(int w) {
            int c = cols(w);
            return Math.max(40, (w - 2 * PADX - (c - 1) * GAP) / c);
        }

        int hFor(int w) {
            int c = cols(w), cl = cell(w), rows = (items.size() + c - 1) / c;
            return rows * cl + Math.max(0, rows - 1) * GAP + 4;
        }

        public Dimension getPreferredSize() {
            return new Dimension(100, hFor(availW()));
        }

        public Dimension getMaximumSize() {
            return new Dimension(Integer.MAX_VALUE, hFor(availW()));
        }

        public void setBounds(int x, int y, int w, int h) {
            boolean wc = w != getWidth();
            super.setBounds(x, y, w, h);
            if (wc && hFor(w) != h) SwingUtilities.invokeLater(this::revalidate);
        }

        int at(int mx, int my) {
            int w = getWidth(), c = cols(w), cl = cell(w);
            int col = (mx - PADX) / (cl + GAP), row = my / (cl + GAP);
            if (mx < PADX || my < 0 || col >= c || (mx - PADX) % (cl + GAP) >= cl || my % (cl + GAP) >= cl) return -1;
            int ix = row * c + col;
            return ix < items.size() ? ix : -1;
        }

        protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            aa(g);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            int w = getWidth(), c = cols(w), cl = cell(w);
            Rectangle clip = g.getClipBounds() != null ? g.getClipBounds() : new Rectangle(0, 0, w, getHeight());
            int r0 = Math.max(0, clip.y / (cl + GAP)), r1 = (clip.y + clip.height) / (cl + GAP);
            for (int r = r0; r <= r1; r++) {
                for (int k = 0; k < c; k++) {
                    int ix = r * c + k;
                    if (ix >= items.size()) break;
                    MItem it = items.get(ix);
                    int x = PADX + k * (cl + GAP), y = r * (cl + GAP);
                    java.awt.image.BufferedImage im = imgs.get(it);
                    if (im == null && asked.add(it)) {
                        final MItem fit = it;
                        thumbAsync(it.file, 320, b -> {
                            if (b != null) imgs.put(fit, b);
                            repaint();
                        });
                    }
                    Shape rr = new RoundRectangle2D.Float(x, y, cl, cl, 28, 28);
                    if (im != null) {
                        Graphics2D t = (Graphics2D) g.create();
                        t.clip(rr);
                        int side = Math.min(im.getWidth(), im.getHeight());
                        t.drawImage(im, x, y, x + cl, y + cl, (im.getWidth() - side) / 2, (im.getHeight() - side) / 2,
                                (im.getWidth() + side) / 2, (im.getHeight() + side) / 2, null);
                        t.dispose();
                    } else {
                        g.setColor(it.kind == 1 ? (dark ? new Color(0x2B2930) : new Color(0xD9D2E3)) : HIGHEST);
                        g.fill(rr);
                        ic(g, it.kind == 1 ? MI_VIDEOCAM : MI_IMAGE, x + cl / 2.0, y + cl / 2.0, 32, alpha(SUBTLE, 150));
                    }
                    if (it.kind == 1) {                                   // video: play badge
                        double cx = x + cl / 2.0, cy = y + cl / 2.0;
                        g.setColor(new Color(0, 0, 0, 120));
                        g.fill(new Ellipse2D.Double(cx - 22, cy - 22, 44, 44));
                        ic(g, MI_PLAY, cx, cy, 28, Color.WHITE);
                    }
                    if (ix == hover) {
                        g.setColor(new Color(0, 0, 0, 46));
                        g.fill(rr);
                    }
                }
            }
            g.dispose();
        }
    }

    /** one document / audio / link / apk row: rounded hover pill with a smooth state layer */
    static class MRow extends JPanel {
        final StateLayer sl;

        MRow(MItem it) {
            super(new BorderLayout(16, 0));
            setOpaque(false);
            setBorder(BorderFactory.createEmptyBorder(8, 20, 8, 20));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            JComponent tile;
            if (it.kind == 3) {
                tile = new JComponent() {
                    protected void paintComponent(Graphics g0) {
                        Graphics2D g = (Graphics2D) g0.create();
                        aa(g);
                        g.setColor(PCONT);
                        g.fill(new RoundRectangle2D.Float(0, 0, 48, 48, 32, 32));
                        ic(g, MI_LINK, 24, 24, 24, ONPCONT);
                        g.dispose();
                    }
                };
                tile.setPreferredSize(new Dimension(48, 48));
            } else {
                tile = new FileTile(it.title, 48);
            }
            JPanel tw = new JPanel(new GridBagLayout());
            tw.setOpaque(false);
            tw.add(tile);
            add(tw, BorderLayout.WEST);
            JPanel t = new JPanel(new GridLayout(2, 1));
            t.setOpaque(false);
            String shownTitle = it.title.endsWith("/") ? it.title.substring(0, it.title.length() - 1) : it.title;
            JLabel a = new JLabel(shownTitle);
            a.setFont(fontFor(Font.PLAIN, 15, shownTitle));
            a.setForeground(TEXT);
            JLabel b = new JLabel(it.sub);
            b.setFont(sysFont(Font.PLAIN, 12));
            b.setForeground(SUBTLE);
            t.add(a);
            t.add(b);
            add(t, BorderLayout.CENTER);
            setMaximumSize(new Dimension(Integer.MAX_VALUE, 72));
            setPreferredSize(new Dimension(100, 72));
            sl = new StateLayer(this);
            addMouseListener(new java.awt.event.MouseAdapter() {
                public void mouseClicked(java.awt.event.MouseEvent e) {
                    if (SwingUtilities.isLeftMouseButton(e)) openItem(it);
                }
            });
        }

        protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            sl.paint(g, new RoundRectangle2D.Float(8, 2, getWidth() - 16, getHeight() - 4, 32, 32), TEXT);
            g.dispose();
        }
    }

    /** M3 filter chip: category icon, label and item count in a fully rounded pill */
    static class MChip extends JComponent {
        final String label;
        final Runnable onClick;
        boolean sel;
        int count;
        final StateLayer sl;

        MChip(String label, Runnable onClick) {
            this.label = label;
            this.onClick = onClick;
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setFont(fontM(14));
            sl = new StateLayer(this);
            fit();
            addMouseListener(new java.awt.event.MouseAdapter() {
                public void mouseClicked(java.awt.event.MouseEvent e) {
                    if (SwingUtilities.isLeftMouseButton(e)) onClick.run();
                }
            });
        }

        String countText() {
            return count > 0 ? String.valueOf(count) : "";
        }

        void fit() {
            FontMetrics fm = getFontMetrics(getFont());
            int w = 12 + 18 + 6 + fm.stringWidth(label) + (count > 0 ? 6 + getFontMetrics(sysFont(Font.PLAIN, 12)).stringWidth(countText()) : 0) + 14;
            setPreferredSize(new Dimension(w, 40));
        }

        void setCount(int n) {
            if (n == count) return;
            count = n;
            fit();
            revalidate();
            repaint();
        }

        protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            aa(g);
            int w = getWidth(), h = getHeight();
            Shape pill = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1, h - 1, h - 1, h - 1);
            if (sel) {
                g.setColor(HOVER);
                g.fill(pill);
            } else {
                g.setColor(OUTLINE);
                g.setStroke(new BasicStroke(1f));
                g.draw(pill);
            }
            sl.paint(g, pill, TEXT);
            ic(g, catIcon(label), 12 + 9, h / 2.0, 18, sel ? PRIMARY : SUBTLE);
            g.setFont(getFont());
            g.setColor(TEXT);
            FontMetrics fm = g.getFontMetrics();
            int x = 12 + 18 + 6;
            g.drawString(label, x, (h + fm.getAscent() - fm.getDescent()) / 2);
            if (count > 0) {
                g.setFont(sysFont(Font.PLAIN, 12));
                g.setColor(sel ? TEXT : SUBTLE);
                FontMetrics f2 = g.getFontMetrics();
                g.drawString(countText(), x + fm.stringWidth(label) + 6, (h + f2.getAscent() - f2.getDescent()) / 2);
            }
            g.dispose();
        }
    }

    /** empty category: round tonal icon, title and a one line hint */
    static class MEmpty extends JComponent {
        final String cat;

        MEmpty(String cat) {
            this.cat = cat;
            setPreferredSize(new Dimension(100, 300));
        }

        protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            aa(g);
            double cx = getWidth() / 2.0, cy = 100;
            g.setColor(PCONT);
            g.fill(new Ellipse2D.Double(cx - 44, cy - 44, 88, 88));
            ic(g, catIcon(cat), cx, cy, 40, ONPCONT);
            String what = cat.equals("All") ? "shared media yet" : cat.toLowerCase(Locale.ROOT) + " yet";
            String t = cat.equals("All") ? "Nothing shared yet" : "No " + what;
            g.setFont(fontM(18));
            g.setColor(TEXT);
            FontMetrics fm = g.getFontMetrics();
            g.drawString(t, (int) (cx - fm.stringWidth(t) / 2.0), (int) cy + 78);
            String sub = "Files, photos and links you share in this chat will appear here.";
            g.setFont(sysFont(Font.PLAIN, 13));
            g.setColor(SUBTLE);
            FontMetrics f2 = g.getFontMetrics();
            g.drawString(sub, (int) (cx - f2.stringWidth(sub) / 2.0), (int) cy + 102);
            g.dispose();
        }
    }

    static List<MItem> mediaItems = new ArrayList<>();
    static String mediaCat = "All";
    static boolean mediaLoaded;
    static JPanel mediaChips, mediaBody;
    static JScrollPane mediaScroll;
    static JLabel mediaSub;

    static void openMedia() {
        if (peerId.isEmpty() || mediaOpen) return;
        clearSel();
        mediaOpen = true;
        mediaLoaded = false;
        mediaCat = "All";
        mediaHost.removeAll();

        JPanel bar = new JPanel(new BorderLayout(10, 0));
        bar.setBackground(SIDEBAR);
        bar.setBorder(headerBorder());
        bar.setPreferredSize(new Dimension(100, 64));
        CircleBtn back = new CircleBtn(12);
        back.setToolTipText("Back (Esc)");
        back.addActionListener(e -> closeMedia());
        AvatarIcon av = new AvatarIcon(40, 5);
        av.tonal = true;
        av.name = peerName.isEmpty() ? "?" : peerName;
        av.photo = peerPhoto(peerId);
        JLabel avl = new JLabel(av);
        JPanel tt = new JPanel(new GridLayout(2, 1));
        tt.setOpaque(false);
        JLabel t1 = new JLabel(peerName);
        t1.setFont(fontFor(Font.PLAIN, 17, peerName));
        t1.setForeground(TEXT);
        mediaSub = new JLabel("Shared media");
        mediaSub.setFont(font(Font.PLAIN, 12));
        mediaSub.setForeground(SUBTLE);
        tt.add(t1);
        tt.add(mediaSub);
        JPanel who = new JPanel(new BorderLayout(10, 0));
        who.setOpaque(false);
        who.add(avl, BorderLayout.WEST);
        who.add(tt, BorderLayout.CENTER);
        JPanel whoWrap = new JPanel(new BorderLayout());
        whoWrap.setOpaque(false);
        whoWrap.add(who, BorderLayout.WEST);
        bar.add(back, BorderLayout.WEST);
        bar.add(whoWrap, BorderLayout.CENTER);

        RoundTop body = new RoundTop();
        mediaChips = new WrapPanel(6, 8);
        mediaChips.setBorder(BorderFactory.createEmptyBorder(14, 14, 6, 14));
        for (String c : MCATS) {
            MChip ch = new MChip(c, () -> {
                mediaCat = c;
                renderMedia();
            });
            mediaChips.add(ch);
        }
        mediaBody = new TrackW();
        mediaBody.setOpaque(false);
        mediaScroll = new JScrollPane(mediaBody, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        mediaScroll.setBorder(BorderFactory.createEmptyBorder());
        mediaScroll.setOpaque(false);
        mediaScroll.getViewport().setOpaque(false);
        mediaScroll.getVerticalScrollBar().setUnitIncrement(24);
        slimScroll(mediaScroll);
        body.add(mediaChips, BorderLayout.NORTH);
        body.add(mediaScroll, BorderLayout.CENTER);
        mediaHost.add(bar, BorderLayout.NORTH);
        mediaHost.add(body, BorderLayout.CENTER);
        headerCards.setVisible(false);
        centerCards.show(centerHost, "media");
        final String id = peerId;
        mediaItems = new ArrayList<>();
        renderMedia();
        new Thread(() -> {
            List<MItem> l = readMedia(id);
            SwingUtilities.invokeLater(() -> {
                if (!mediaOpen || !id.equals(peerId)) return;
                mediaItems = l;
                mediaLoaded = true;
                renderMedia();
            });
        }, "qc-media").start();
    }

    static void closeMedia() {
        if (!mediaOpen) return;
        mediaOpen = false;
        headerCards.setVisible(true);
        centerCards.show(centerHost, "chat");
        mediaHost.removeAll();
        mediaItems = new ArrayList<>();
    }

    static JLabel dayLabel(String text) {
        JLabel l = new JLabel(text);
        l.setFont(fontM(13));
        l.setForeground(SUBTLE);
        l.setBorder(BorderFactory.createEmptyBorder(16, 20, 8, 16));
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        return l;
    }

    static void renderMedia() {
        int ix = 0;
        int ci = Arrays.asList(MCATS).indexOf(mediaCat);
        for (Component c : mediaChips.getComponents()) {
            MChip mc = (MChip) c;
            mc.sel = ix++ == ci;
            int n = 0;
            for (MItem i : mediaItems) if (inCat(i, mc.label)) n++;
            mc.setCount(n);
            mc.repaint();
        }
        if (mediaSub != null) mediaSub.setText(mediaLoaded ? "Shared media - " + mediaItems.size() + (mediaItems.size() == 1 ? " item" : " items") : "Shared media");
        List<MItem> sel = new ArrayList<>();
        for (MItem i : mediaItems) if (inCat(i, mediaCat)) sel.add(i);
        mediaBody.removeAll();
        if (!mediaLoaded) {
            // still reading the chat history: show nothing instead of a wrong "empty" screen
        } else if (sel.isEmpty()) {
            mediaBody.add(new MEmpty(mediaCat), BorderLayout.NORTH);
        } else {
            JPanel col = new JPanel();
            col.setOpaque(false);
            col.setLayout(new BoxLayout(col, BoxLayout.Y_AXIS));
            col.setBorder(BorderFactory.createEmptyBorder(0, 0, 18, 0));
            int i = 0;
            while (i < sel.size()) {                                   // newest first, grouped by day
                String day = dayHeader(sel.get(i).time);
                List<MItem> media = new ArrayList<>(), others = new ArrayList<>();
                while (i < sel.size() && dayHeader(sel.get(i).time).equals(day)) {
                    MItem m = sel.get(i++);
                    ((m.kind == 0 || m.kind == 1) ? media : others).add(m);
                }
                col.add(dayLabel(day));
                if (!media.isEmpty()) {
                    MGrid gr = new MGrid(media);
                    gr.setAlignmentX(Component.LEFT_ALIGNMENT);
                    col.add(gr);
                }
                for (MItem m : others) {
                    MRow r = new MRow(m);
                    r.setAlignmentX(Component.LEFT_ALIGNMENT);
                    col.add(r);
                }
            }
            mediaBody.add(col, BorderLayout.NORTH);
        }
        mediaChips.revalidate();
        mediaBody.revalidate();
        mediaBody.repaint();
        mediaScroll.getVerticalScrollBar().setValue(0);
    }


    // ---------------------------------------------------------------- native OS pickers (modern Explorer dialog)
    static boolean pickerBusy;

    static final String[] PS_FILES = {
            "$ErrorActionPreference = 'Stop'",
            "function Out-Utf8([string]$t) { $b = [System.Text.Encoding]::UTF8.GetBytes($t + \"`n\"); $s = [Console]::OpenStandardOutput(); $s.Write($b, 0, $b.Length); $s.Flush() }",
            "try {",
            "  Add-Type -AssemblyName System.Windows.Forms",
            "  [System.Windows.Forms.Application]::EnableVisualStyles()",
            "  $o = New-Object System.Windows.Forms.OpenFileDialog",
            "  $o.Multiselect = ($env:QC_MULTI -eq '1')",
            "  $o.Title = $env:QC_TITLE",
            "  $o.CheckFileExists = $true",
            "  $o.RestoreDirectory = $true",
            "  if ($env:QC_FILTER) { $o.Filter = $env:QC_FILTER }",
            "  if ($env:QC_START -and (Test-Path -LiteralPath $env:QC_START)) { $o.InitialDirectory = $env:QC_START }",
            "  $owner = New-Object System.Windows.Forms.Form",
            "  $owner.TopMost = $true",
            "  if ($o.ShowDialog($owner) -eq [System.Windows.Forms.DialogResult]::OK) { Out-Utf8 (($o.FileNames) -join \"`n\") } else { Out-Utf8 'QC_CANCEL' }",
            "} catch { [Console]::Error.WriteLine($_.Exception.ToString()); exit 1 }"
    };
    static final String[] PS_FOLDER = {
            "$ErrorActionPreference = 'Stop'",
            "function Out-Utf8([string]$t) { $b = [System.Text.Encoding]::UTF8.GetBytes($t + \"`n\"); $s = [Console]::OpenStandardOutput(); $s.Write($b, 0, $b.Length); $s.Flush() }",
            "try {",
            "Add-Type -TypeDefinition @'",
            "using System;",
            "using System.Runtime.InteropServices;",
            "public static class QcFolder {",
            "  [ComImport, Guid(\"DC1C5A9C-E88A-4dde-A5A1-60F82A20AEF7\")] class FOD {}",
            "  [ComImport, Guid(\"42f85136-db7e-439c-85f1-e4075d135fc8\"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]",
            "  interface IFD {",
            "    [PreserveSig] int Show(IntPtr p);",
            "    void SetFileTypes(uint n, IntPtr t);",
            "    void SetFileTypeIndex(uint i);",
            "    void GetFileTypeIndex(out uint i);",
            "    void Advise(IntPtr e, out uint c);",
            "    void Unadvise(uint c);",
            "    void SetOptions(uint o);",
            "    void GetOptions(out uint o);",
            "    void SetDefaultFolder(ISI s);",
            "    void SetFolder(ISI s);",
            "    void GetFolder(out ISI s);",
            "    void GetCurrentSelection(out ISI s);",
            "    void SetFileName([MarshalAs(UnmanagedType.LPWStr)] string n);",
            "    void GetFileName([MarshalAs(UnmanagedType.LPWStr)] out string n);",
            "    void SetTitle([MarshalAs(UnmanagedType.LPWStr)] string t);",
            "    void SetOkButtonLabel([MarshalAs(UnmanagedType.LPWStr)] string t);",
            "    void SetFileNameLabel([MarshalAs(UnmanagedType.LPWStr)] string t);",
            "    void GetResult(out ISI s);",
            "    void AddPlace(ISI s, int f);",
            "    void SetDefaultExtension([MarshalAs(UnmanagedType.LPWStr)] string e);",
            "    void Close(int hr);",
            "    void SetClientGuid(ref Guid g);",
            "    void ClearClientData();",
            "    void SetFilter(IntPtr f);",
            "  }",
            "  [ComImport, Guid(\"43826d1e-e718-42ee-bc55-a1e261c37bfe\"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]",
            "  interface ISI {",
            "    void BindToHandler(IntPtr p, ref Guid b, ref Guid r, out IntPtr o);",
            "    void GetParent(out ISI s);",
            "    void GetDisplayName(uint n, [MarshalAs(UnmanagedType.LPWStr)] out string s);",
            "    void GetAttributes(uint m, out uint a);",
            "    void Compare(ISI o, uint h, out int r);",
            "  }",
            "  [DllImport(\"shell32.dll\", CharSet = CharSet.Unicode, PreserveSig = false)]",
            "  static extern void SHCreateItemFromParsingName(string p, IntPtr b, ref Guid r, out ISI s);",
            "  [DllImport(\"user32.dll\")] static extern IntPtr GetForegroundWindow();",
            "  public static string Pick(string title, string start) {",
            "    IFD d = (IFD)new FOD();",
            "    uint o; d.GetOptions(out o);",
            "    d.SetOptions(o | 0x20 | 0x40 | 0x800);",
            "    d.SetTitle(title);",
            "    if (!string.IsNullOrEmpty(start)) {",
            "      try { Guid g = new Guid(\"43826d1e-e718-42ee-bc55-a1e261c37bfe\"); ISI s; SHCreateItemFromParsingName(start, IntPtr.Zero, ref g, out s); d.SetFolder(s); } catch (Exception) { }",
            "    }",
            "    int hr = d.Show(GetForegroundWindow());",
            "    if (hr == unchecked((int)0x800704C7)) return \"\";",
            "    if (hr != 0) throw new Exception(\"hr \" + hr);",
            "    ISI r; d.GetResult(out r);",
            "    string p; r.GetDisplayName(0x80058000u, out p);",
            "    return p;",
            "  }",
            "}",
            "'@",
            "  $r = [QcFolder]::Pick($env:QC_TITLE, $env:QC_START)",
            "  if ([string]::IsNullOrEmpty($r)) { Out-Utf8 'QC_CANCEL' } else { Out-Utf8 $r }",
            "} catch { [Console]::Error.WriteLine($_.Exception.ToString()); exit 1 }"
    };


    static final String[] PY_PICK = {
            "import sys",
            "try:",
            "    import gi",
            "    gi.require_version('Gtk', '3.0')",
            "    from gi.repository import Gtk",
            "except Exception:",
            "    sys.exit(2)",
            "folder = sys.argv[1] == '1'",
            "multi = sys.argv[2] == '1'",
            "title = sys.argv[3]",
            "start = sys.argv[4]",
            "act = Gtk.FileChooserAction.SELECT_FOLDER if folder else Gtk.FileChooserAction.OPEN",
            "d = Gtk.FileChooserNative.new(title, None, act, '_Open', '_Cancel')",
            "d.set_select_multiple(multi)",
            "if start:",
            "    d.set_current_folder(start)",
            "r = d.run()",
            "if r == Gtk.ResponseType.ACCEPT:",
            "    for f in d.get_filenames():",
            "        print(f)",
            "    sys.stdout.flush()",
            "else:",
            "    print('QC_CANCEL')"
    };

    /** runs one picker program; returns {exit code, output lines} or null when the program does not exist */
    static Object[] runPicker(List<String> cmd, Map<String, String> env) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (env != null) pb.environment().putAll(env);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            Process pr = pb.start();
            pr.getOutputStream().close();
            List<String> lines = new ArrayList<>();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(pr.getInputStream(), StandardCharsets.UTF_8))) {
                String ln;
                while ((ln = br.readLine()) != null) {
                    ln = ln.trim();
                    if (!ln.isEmpty()) lines.add(ln);
                }
            }
            return new Object[]{pr.waitFor(), lines};
        } catch (Throwable e) {
            return null;
        }
    }

    /** Linux: the desktop's own chooser (GNOME Files / KDE via the portal), then zenity, then kdialog. null = none worked. */
    static List<File> linuxPick(boolean folder, boolean multi, String title, String start) {
        List<File> out = new ArrayList<>();
        // 1) GTK file chooser through the desktop portal = the real system dialog (Nautilus style on GNOME)
        Map<String, String> env = new HashMap<>();
        env.put("GTK_USE_PORTAL", "1");
        Object[] r = runPicker(Arrays.asList("python3", "-c", String.join("\n", PY_PICK), folder ? "1" : "0", multi ? "1" : "0", title, start), env);
        if (r != null && (Integer) r[0] == 0) {
            @SuppressWarnings("unchecked") List<String> ls = (List<String>) r[1];
            for (String l : ls) if (!l.equals("QC_CANCEL")) out.add(new File(l));
            return out;
        }
        // 2) zenity
        List<String> z = new ArrayList<>(Arrays.asList("zenity", "--file-selection", "--title=" + title,
                "--filename=" + start + File.separator, "--separator=\n"));
        if (folder) z.add("--directory");
        if (multi) z.add("--multiple");
        r = runPicker(z, null);
        if (r != null && ((Integer) r[0] == 0 || (Integer) r[0] == 1)) {
            @SuppressWarnings("unchecked") List<String> ls = (List<String>) r[1];
            if ((Integer) r[0] == 0) for (String l : ls) out.add(new File(l));
            return out;
        }
        // 3) kdialog
        List<String> k = new ArrayList<>();
        k.add("kdialog");
        if (folder) k.addAll(Arrays.asList("--getexistingdirectory", start));
        else {
            k.addAll(Arrays.asList("--getopenfilename", start, "*"));
            if (multi) k.addAll(Arrays.asList("--multiple", "--separate-output"));
        }
        k.add("--title");
        k.add(title);
        r = runPicker(k, null);
        if (r != null && ((Integer) r[0] == 0 || (Integer) r[0] == 1)) {
            @SuppressWarnings("unchecked") List<String> ls = (List<String>) r[1];
            if ((Integer) r[0] == 0) for (String l : ls) out.add(new File(l));
            return out;
        }
        return null;
    }

    /**
     * Opens the real Windows Explorer file / folder dialog (modern one, not the old AWT / Swing look).
     * Returns the picked files, an EMPTY list when the user cancelled, or null when no native picker is available
     * (caller then uses the old Java dialog). The UI stays alive (secondary event loop) while the dialog is open.
     */
    static List<File> nativePick(boolean folder, boolean multi, String title, String filter) {
        if (pickerBusy) return new ArrayList<>();
        final String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        final boolean win = os.contains("win");
        final boolean linux = os.contains("linux") || os.contains("nux");
        if (!win && !linux) return null;
        pickerBusy = true;
        final List<File>[] res = new List[]{null};
        final SecondaryLoop loop = Toolkit.getDefaultToolkit().getSystemEventQueue().createSecondaryLoop();
        final String start = lastBrowseDir != null && lastBrowseDir.isDirectory() ? lastBrowseDir.getAbsolutePath()
                : System.getProperty("user.home");
        Thread t = new Thread(() -> {
            try {
                if (!win) {
                    res[0] = linuxPick(folder, multi, title, start);
                    SwingUtilities.invokeLater(loop::exit);
                    return;
                }
                ProcessBuilder pb;
                if (win) {
                    String script = String.join("\n", folder ? PS_FOLDER : PS_FILES);
                    String b64 = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
                    pb = new ProcessBuilder("powershell.exe", "-NoProfile", "-STA", "-ExecutionPolicy", "Bypass", "-EncodedCommand", b64);
                    pb.environment().put("QC_TITLE", title);
                    pb.environment().put("QC_START", start);
                    pb.environment().put("QC_MULTI", multi ? "1" : "0");
                    pb.environment().put("QC_FILTER", filter == null ? "" : filter);
                } else {
                    List<String> c = new ArrayList<>(Arrays.asList("zenity", "--file-selection", "--title=" + title,
                            "--filename=" + start + File.separator, "--separator=\n"));
                    if (folder) c.add("--directory");
                    if (multi) c.add("--multiple");
                    pb = new ProcessBuilder(c);
                }
                pb.redirectErrorStream(false);
                final File logf = new File(System.getProperty("user.home"), ".quickchat-desktop" + File.separator + "picker.log");
                try {
                    logf.getParentFile().mkdirs();
                    pb.redirectError(ProcessBuilder.Redirect.to(logf));     // powershell errors end up here
                } catch (Throwable ignored) {
                    pb.redirectError(ProcessBuilder.Redirect.DISCARD);
                }
                Process pr = pb.start();
                pr.getOutputStream().close();
                List<String> lines = new ArrayList<>();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(pr.getInputStream(), StandardCharsets.UTF_8))) {
                    String ln;
                    while ((ln = br.readLine()) != null) {
                        ln = ln.replace("\uFEFF", "").trim();
                        if (!ln.isEmpty()) lines.add(ln);
                    }
                }
                int code = pr.waitFor();
                List<File> out = new ArrayList<>();
                if (win) {
                    if (code != 0 && lines.isEmpty()) {
                        res[0] = null;              // powershell failed: use the old dialog
                    } else {
                        for (String l : lines) if (!l.equals("QC_CANCEL")) out.add(new File(l));
                        res[0] = out;
                    }
                } else {
                    if (code == 0) for (String l : lines) out.add(new File(l));
                    res[0] = code == 0 || code == 1 ? out : null;   // zenity: 1 = cancelled
                }
            } catch (Throwable ex) {
                res[0] = null;
                try {
                    Files.write(new File(System.getProperty("user.home"), ".quickchat-desktop" + File.separator + "picker.log").toPath(),
                            ("Java side error: " + ex + "\n").getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                } catch (Throwable ignored) {
                }
            }
            SwingUtilities.invokeLater(loop::exit);
        }, "qc-native-picker");
        t.setDaemon(true);
        t.start();
        loop.enter();
        pickerBusy = false;
        try {
            frame.toFront();
        } catch (Throwable ignored) {
        }
        return res[0];
    }

    /** native OS file picker: real Explorer dialog, multi-select, remembers the last folder */
    static void chooseFiles() {
        List<File> picked = nativePick(false, true, "Select files to send", "All files (*.*)|*.*");
        if (picked != null) {
            if (!picked.isEmpty()) {
                lastBrowseDir = picked.get(0).getParentFile();
                sendFiles(picked);
            }
            return;
        }
        // fallback: old Java dialog
        FileDialog dialog = new FileDialog(frame, "Select files to send", FileDialog.LOAD);
        dialog.setMultipleMode(true);
        if (lastBrowseDir != null) dialog.setDirectory(lastBrowseDir.getAbsolutePath());
        dialog.setVisible(true);
        File[] selected = dialog.getFiles();
        if (selected != null && selected.length > 0) {
            lastBrowseDir = selected[0].getParentFile();
            sendFiles(Arrays.asList(selected));
        }
    }

    // ---------------------------------------------------------------- recent media picker (newest first)
    static final Set<String> MEDIA_EXT = new HashSet<>(Arrays.asList("jpg", "jpeg", "png", "gif", "webp", "bmp",
            "heic", "mp4", "mkv", "mov", "avi", "webm", "3gp", "mp3", "m4a", "wav", "ogg", "opus", "flac", "pdf"));
    static final Set<String> IMG_EXT = new HashSet<>(Arrays.asList("jpg", "jpeg", "png", "gif", "bmp", "wbmp"));
    static File lastBrowseDir;

    static String ext(File f) {
        String n = f.getName();
        int i = n.lastIndexOf('.');
        return i < 0 ? "" : n.substring(i + 1).toLowerCase(Locale.ROOT);
    }

    /** XDG user dirs on Linux (Pictures may be renamed / translated), plain names elsewhere */
    static List<File> mediaRoots() {
        String home = System.getProperty("user.home");
        LinkedHashSet<File> roots = new LinkedHashSet<>();
        try {
            File xdg = new File(home, ".config/user-dirs.dirs");
            if (xdg.isFile()) {
                for (String line : Files.readAllLines(xdg.toPath(), StandardCharsets.UTF_8)) {
                    line = line.trim();
                    if (!line.startsWith("XDG_") || !line.contains("=")) continue;
                    String k = line.substring(0, line.indexOf('='));
                    if (!(k.equals("XDG_PICTURES_DIR") || k.equals("XDG_DOWNLOAD_DIR") || k.equals("XDG_VIDEOS_DIR")
                            || k.equals("XDG_DESKTOP_DIR") || k.equals("XDG_DOCUMENTS_DIR"))) continue;
                    String v = line.substring(line.indexOf('=') + 1).trim().replace("\"", "").replace("$HOME", home);
                    if (!v.isEmpty()) roots.add(new File(v));
                }
            }
        } catch (Exception ignored) {
        }
        for (String n : new String[]{"Pictures", "Downloads", "Videos", "Desktop", "Documents", "Pictures/Screenshots"})
            roots.add(new File(home, n));
        List<File> out = new ArrayList<>();
        for (File r : roots) if (r.isDirectory()) out.add(r);
        return out;
    }

    static void scanMedia(File dir, int depth, List<File> out, Set<String> seen) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.getName().startsWith(".")) continue;
            if (f.isDirectory()) {
                if (depth > 0) scanMedia(f, depth - 1, out, seen);
            } else if (MEDIA_EXT.contains(ext(f))) {
                try {
                    if (seen.add(f.getCanonicalPath())) out.add(f);
                } catch (IOException ignored) {
                }
            }
        }
    }

    /** one picture / file in the picker: rounded thumbnail, primary check circle when selected */
    static class MediaCell extends JComponent {
        final File f;
        boolean sel;
        java.awt.image.BufferedImage thumb;
        float k = 0f;                    // selection animation 0..1
        javax.swing.Timer t;
        boolean hover;

        MediaCell(File f) {
            this.f = f;
            setPreferredSize(new Dimension(116, 116));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            String n = f.getName();
            setToolTipText(n + "  -  " + new java.text.SimpleDateFormat("d MMM yyyy, HH:mm").format(new Date(f.lastModified())));
            addMouseListener(new java.awt.event.MouseAdapter() {
                public void mouseEntered(java.awt.event.MouseEvent e) {
                    hover = true;
                    repaint();
                }

                public void mouseExited(java.awt.event.MouseEvent e) {
                    hover = false;
                    repaint();
                }
            });
        }

        void setSel(boolean v) {
            sel = v;
            if (t != null) t.stop();
            t = new javax.swing.Timer(15, e -> {
                k += (sel ? 1 : -1) * 15f / 140f;
                if (k >= 1f || k <= 0f) {
                    k = sel ? 1f : 0f;
                    t.stop();
                }
                repaint();
            });
            t.start();
        }

        protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            aa(g);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            int w = getWidth(), h = getHeight();
            float inset = 8f * k;                                 // picture shrinks a little when selected
            RoundRectangle2D.Float shape = new RoundRectangle2D.Float(inset, inset, w - 2 * inset, h - 2 * inset, 24, 24);
            Graphics2D c = (Graphics2D) g.create();
            c.clip(shape);
            if (thumb != null) {
                double sc = Math.max((w - 2 * inset) / thumb.getWidth(), (h - 2 * inset) / thumb.getHeight());
                int tw = (int) Math.ceil(thumb.getWidth() * sc), th = (int) Math.ceil(thumb.getHeight() * sc);
                c.drawImage(thumb, (int) (w - tw) / 2, (int) (h - th) / 2, tw, th, null);
            } else {
                c.setColor(fileColor(ext(f)));
                c.fill(shape);
                String x = ext(f).toUpperCase();
                ic(c, fileIcon(ext(f)), w / 2.0, h / 2.0 - 8, 32, Color.WHITE);
                c.setColor(Color.WHITE);
                c.setFont(font(Font.BOLD, 11));
                String tag = x.length() > 5 ? x.substring(0, 5) : x;
                FontMetrics fm = c.getFontMetrics();
                c.drawString(tag, (w - fm.stringWidth(tag)) / 2, h / 2 + 24);
            }
            if (hover && !sel) {
                c.setColor(alpha(Color.BLACK, 28));
                c.fill(shape);
            }
            c.dispose();
            if (k > 0f) {                                         // primary check circle, top-left
                int a = (int) (255 * k);
                g.setColor(alpha(PRIMARY, a));
                g.fillOval(8, 8, 24, 24);
                g.setClip(null);
                ic(g, IC_CHECK, 20, 20, 16, alpha(ONPRIM, a));
            }
            g.dispose();
        }
    }

    static void showRecentPicker() {
        final QcDialog dlg = new QcDialog(frame, "Send files", 700);
        final LinkedHashSet<File> picked = new LinkedHashSet<>();
        final JPanel grid = new JPanel(new WrapLayout(FlowLayout.LEFT, 6, 6));
        grid.setOpaque(false);
        final JLabel status = new JLabel("Looking for the newest files...");
        status.setForeground(SUBTLE);
        status.setFont(font(Font.PLAIN, 13));
        final PillBtn send = new PillBtn("Send", 1);
        send.setEnabled(false);
        PillBtn browse = new PillBtn("Browse all files...", 0);
        PillBtn cancel = new PillBtn("Cancel", 0);
        final Runnable upd = () -> {
            send.setText(picked.isEmpty() ? "Send" : "Send (" + picked.size() + ")");
            send.setEnabled(!picked.isEmpty());
        };

        JScrollPane sp = new JScrollPane(grid, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        sp.setBorder(null);
        sp.setOpaque(false);
        sp.getViewport().setOpaque(false);
        sp.getVerticalScrollBar().setUnitIncrement(32);
        slimScroll(sp);
        dlg.content.add(status, BorderLayout.NORTH);
        dlg.content.add(sp, BorderLayout.CENTER);
        ((JComponent) dlg.content.getComponent(0)).setBorder(BorderFactory.createEmptyBorder(0, 0, 8, 0));
        dlg.buttons.setLayout(new BorderLayout());
        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        right.setOpaque(false);
        right.add(cancel);
        right.add(send);
        dlg.buttons.add(browse, BorderLayout.WEST);
        dlg.buttons.add(right, BorderLayout.EAST);

        cancel.addActionListener(e -> dlg.dispose());
        send.addActionListener(e -> {
            List<File> l = new ArrayList<>(picked);
            dlg.dispose();
            sendFiles(l);
        });
        browse.addActionListener(e -> {
            dlg.dispose();
            chooseFiles();
        });

        // scan + thumbnails off the UI thread; newest file first
        new Thread(() -> {
            List<File> all = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (File r : mediaRoots()) scanMedia(r, 3, all, seen);
            final Map<File, Long> mt = new HashMap<>();
            for (File f : all) mt.put(f, f.lastModified());
            all.sort((a, b) -> Long.compare(mt.get(b), mt.get(a)));
            final List<File> top300 = all.size() > 300 ? all.subList(0, 300) : all;
            SwingUtilities.invokeLater(() -> {
                status.setText(top300.isEmpty() ? "Nothing found - use Browse" : top300.size() + " recent files (newest first)");
                final List<MediaCell> cells = new ArrayList<>();
                for (File f : top300) {
                    final MediaCell c = new MediaCell(f);
                    c.addMouseListener(new java.awt.event.MouseAdapter() {
                        @Override
                        public void mouseClicked(java.awt.event.MouseEvent e) {
                            if (e.getClickCount() == 2) {      // double click = send just this one
                                dlg.dispose();
                                sendFiles(Collections.singletonList(f));
                                return;
                            }
                            c.setSel(!c.sel);
                            if (c.sel) picked.add(f);
                            else picked.remove(f);
                            upd.run();
                        }
                    });
                    grid.add(c);
                    cells.add(c);
                }
                grid.revalidate();
                grid.repaint();
                new Thread(() -> {
                    for (int i = 0; i < top300.size(); i++) {
                        File f = top300.get(i);
                        if (!IMG_EXT.contains(ext(f))) continue;
                        try {
                            java.awt.image.BufferedImage im = javax.imageio.ImageIO.read(f);
                            if (im == null) continue;
                            double k = Math.max(116.0 / im.getWidth(), 116.0 / im.getHeight());
                            int w = Math.max(1, (int) (im.getWidth() * k)), h = Math.max(1, (int) (im.getHeight() * k));
                            java.awt.image.BufferedImage th = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_ARGB);
                            Graphics2D g = th.createGraphics();
                            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                            g.drawImage(im, 0, 0, w, h, null);
                            g.dispose();
                            final MediaCell c = cells.get(i);
                            SwingUtilities.invokeLater(() -> {
                                c.thumb = th;
                                c.repaint();
                            });
                        } catch (Throwable ignored) {
                        }
                    }
                }, "qc-thumbs").start();
            });
        }, "qc-scan").start();
        dlg.open(560);
    }

    /** FlowLayout that wraps inside a scroll pane (reports the right preferred height) */
    static class WrapLayout extends FlowLayout {
        WrapLayout(int align, int hgap, int vgap) {
            super(align, hgap, vgap);
        }

        @Override
        public Dimension preferredLayoutSize(Container t) {
            return size(t);
        }

        @Override
        public Dimension minimumLayoutSize(Container t) {
            return size(t);
        }

        private Dimension size(Container t) {
            synchronized (t.getTreeLock()) {
                int w = t.getParent() != null ? t.getParent().getWidth() : 0;
                if (w <= 0) w = Integer.MAX_VALUE;
                Insets in = t.getInsets();
                int max = w - in.left - in.right - getHgap() * 2;
                int x = 0, y = getVgap(), rowH = 0;
                for (Component c : t.getComponents()) {
                    if (!c.isVisible()) continue;
                    Dimension d = c.getPreferredSize();
                    if (x + d.width > max && x > 0) {
                        y += rowH + getVgap();
                        x = 0;
                        rowH = 0;
                    }
                    x += d.width + getHgap();
                    rowH = Math.max(rowH, d.height);
                }
                y += rowH + getVgap();
                return new Dimension(w == Integer.MAX_VALUE ? x : w, y + in.top + in.bottom);
            }
        }
    }

    // ---------------------------------------------------------------- discovery
    static void startDiscovery() {
        Thread t = new Thread(() -> {
            while (true) {
                try (DatagramSocket ds = new DatagramSocket(null)) {
                    ds.setReuseAddress(true);
                    ds.bind(new InetSocketAddress(UDP_PORT));
                    byte[] buf = new byte[1024];
                    while (true) {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        ds.receive(p);
                        String s = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                        String[] a = s.split("\\|");
                        if (a.length >= 4 && a[0].equals("QCWANT1")) {      // phone user tapped this PC: connect to it
                            handleWant(a, p.getAddress().getHostAddress());
                            continue;
                        }
                        // QCLAN1 = phone, QCDSK1 = another desktop running this app
                        if (a.length < 4 || !(a[0].equals("QCLAN1") || a[0].equals("QCDSK1"))) continue;
                        if (a[1].equals(myId)) continue;                       // my own beacon
                        Device d = devices.get(a[1]);
                        if (d == null) {
                            d = new Device();
                            d.id = a[1];
                            devices.put(d.id, d);
                        }
                        d.name = a[2];
                        d.ip = p.getAddress().getHostAddress();
                        try {
                            d.port = Integer.parseInt(a[3].trim());
                        } catch (Exception e) {
                            d.port = TCP_PORT;
                        }
                        d.seen = System.currentTimeMillis();
                    }
                } catch (Exception e) {
                    addLog("Discovery error: " + e.getMessage());
                    try {
                        Thread.sleep(3000);
                    } catch (InterruptedException ie) {
                        return;
                    }
                }
            }
        }, "qc-discovery");
        t.setDaemon(true);
        t.start();
    }

    /** Phone asked "connect to me" (it tapped this PC in its list): same as clicking that phone's chat here. */
    static volatile String lastWantId = "";
    static volatile long lastWantAt = 0;
    static boolean wantDialogOpen = false;

    static void handleWant(String[] a, String ip) {
        final String id = a[1];
        long now = System.currentTimeMillis();
        if (id.equals(lastWantId) && now - lastWantAt < 5000) return;      // phone sends the request 3 times
        lastWantId = id;
        lastWantAt = now;
        final ChatRow r = new ChatRow();
        r.id = id;
        r.name = a[2];
        r.ip = ip;
        try {
            r.port = Integer.parseInt(a[3].trim());
        } catch (Exception e) {
            r.port = TCP_PORT;
        }
        r.online = true;
        Device d = devices.get(id);
        if (d == null) {
            d = new Device();
            d.id = id;
            devices.put(id, d);
        }
        d.name = r.name;
        d.ip = ip;
        d.port = r.port;
        d.seen = now;
        SwingUtilities.invokeLater(() -> {
            if (connected && id.equals(peerId)) return;
            if (wantDialogOpen) return;
            wantDialogOpen = true;
            try {
                if (frame != null) {
                    frame.setVisible(true);
                    frame.toFront();
                }
                notifyUser(r.name, "wants to connect");
                // like the phone: the user must accept before anything connects
                if (!confirm(r.name + " wants to connect", "Accept the connection request?", "Accept", "Decline"))
                    return;
                openChat(r, true);       // the phone asked and the user accepted: connect now
            } finally {
                wantDialogOpen = false;
            }
        });
    }

    /** Tells the phones on the Wi-Fi that this PC exists: "QCDSK1|id|name|tcpPort" (UDP broadcast every 2 s). */
    static void startBeacon() {
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    String nm = (myName == null || myName.trim().isEmpty() ? "Desktop" : myName).replace("|", " ").trim();
                    byte[] b = ("QCDSK1|" + myId + "|" + nm + "|" + TCP_PORT).getBytes(StandardCharsets.UTF_8);
                    Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces();
                    while (en != null && en.hasMoreElements()) {
                        NetworkInterface ni = en.nextElement();
                        if (!ni.isUp() || ni.isLoopback()) continue;
                        for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                            InetAddress bc = ia.getBroadcast();
                            if (bc == null) continue;                       // IPv4 only
                            // one socket per network card, bound to its own address, so the packet really leaves through
                            // that card: works on a router-less LAN, a phone hotspot, a cable (169.254.x.x) and with no internet at all
                            try (DatagramSocket ds = new DatagramSocket(new InetSocketAddress(ia.getAddress(), 0))) {
                                ds.setBroadcast(true);
                                ds.send(new DatagramPacket(b, b.length, bc, UDP_PORT));
                                ds.send(new DatagramPacket(b, b.length, InetAddress.getByName("255.255.255.255"), UDP_PORT));
                            } catch (Exception ignored) {
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }, "qc-beacon");
        t.setDaemon(true);
        t.start();
    }

    // ---------------------------------------------------------------- Windows firewall (one-time, automatic)
    static boolean fwRuleExists() {
        try {
            Process p = new ProcessBuilder("netsh", "advfirewall", "firewall", "show", "rule", "name=QuickChat TCP")
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            return p.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Windows only. Discovery (UDP 45898) and incoming connections (TCP 45899) are blocked by the firewall until
     * allowed, and the default Windows prompt is easy to answer wrongly (hotspot networks count as "Public").
     * So on the first start we add both rules ourselves (limited to the local subnet) with a single UAC prompt.
     */
    static void ensureFirewall() {
        try {
            if (!System.getProperty("os.name", "").toLowerCase().contains("win")) return;
            File done = new File(profDir(), "firewall-ok.txt");
            if (done.exists()) return;
            if (fwRuleExists()) {
                Files.write(done.toPath(), "ok".getBytes(StandardCharsets.UTF_8));
                return;
            }
            final boolean[] go = {false};
            SwingUtilities.invokeAndWait(() -> go[0] = confirm("Allow QuickChat on this network",
                    "So other devices can find this PC, QuickChat must be allowed through Windows Firewall. "
                            + "Windows will ask for permission once.", "Allow", "Not now"));
            if (!go[0]) return;
            File bat = File.createTempFile("qcfw", ".bat");
            String r = "netsh advfirewall firewall delete rule name=\"QuickChat UDP\" >nul 2>&1\r\n"
                    + "netsh advfirewall firewall delete rule name=\"QuickChat TCP\" >nul 2>&1\r\n"
                    + "netsh advfirewall firewall add rule name=\"QuickChat UDP\" dir=in action=allow protocol=UDP localport="
                    + UDP_PORT + " profile=any remoteip=localsubnet\r\n"
                    + "netsh advfirewall firewall add rule name=\"QuickChat TCP\" dir=in action=allow protocol=TCP localport="
                    + TCP_PORT + " profile=any remoteip=localsubnet\r\n";
            Files.write(bat.toPath(), r.getBytes(StandardCharsets.UTF_8));
            String path = bat.getAbsolutePath().replace("'", "''");
            Process p = new ProcessBuilder("powershell", "-NoProfile", "-Command",
                    "Start-Process -FilePath '" + path + "' -Verb RunAs -WindowStyle Hidden -Wait")
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            p.waitFor();
            bat.delete();
            if (fwRuleExists()) Files.write(done.toPath(), "ok".getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    // ---------------------------------------------------------------- incoming connections (desktop <-> desktop)
    static volatile boolean serverErrLogged;
    static final java.util.concurrent.atomic.AtomicBoolean incomingAsking = new java.util.concurrent.atomic.AtomicBoolean();

    /** Listens on TCP 45899 so that another PC running QuickChat Desktop can connect to this one (phones have their own listener). */
    static void startServer() {
        Thread t = new Thread(() -> {
            while (true) {
                try (ServerSocket ss = new ServerSocket()) {
                    ss.setReuseAddress(true);
                    ss.bind(new InetSocketAddress(TCP_PORT));
                    serverErrLogged = false;
                    while (true) {
                        final Socket c = ss.accept();
                        Thread h = new Thread(() -> serveIncoming(c), "qc-serve");
                        h.setDaemon(true);
                        h.start();
                    }
                } catch (Exception e) {
                    if (!serverErrLogged) {
                        serverErrLogged = true;
                        addLog("Cannot listen on TCP " + TCP_PORT + ": " + e.getMessage());
                    }
                    try {
                        Thread.sleep(3000);
                    } catch (InterruptedException ie) {
                        return;
                    }
                }
            }
        }, "qc-listen");
        t.setDaemon(true);
        t.start();
    }

    /** Another desktop sent {"t":"hello"}: ask the user, answer {"t":"hello_ok"} and then run the normal receive loop. */
    static void serveIncoming(Socket s) {
        boolean mine = false;
        boolean asking = false;
        try {
            final String ip = s.getInetAddress().getHostAddress();
            s.setReceiveBufferSize(1 << 20);
            s.setSendBufferSize(2 << 20);
            s.setTcpNoDelay(true);
            s.setSoTimeout(10000);                     // the hello must arrive right away
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 256 * 1024));
            DataOutputStream o = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 256 * 1024));
            int type = in.readUnsignedByte();
            int len = in.readInt();
            if (type != F_JSON || len < 0 || len > 65536) return;
            byte[] hp = new byte[len];
            in.readFully(hp);
            Map<String, Object> h = asMap(parse(new String(hp, StandardCharsets.UTF_8)));
            if (!"hello".equals(str(h.get("t")))) return;
            if (connected || sock != null) return;     // already busy with another chat
            final String pid = str(h.get("id"));
            final String pn = str(h.get("name"));
            final String code = str(h.get("code"));
            final String who = pn.isEmpty() ? ip : pn;

            if (!incomingAsking.compareAndSet(false, true)) return;    // one request dialog at a time
            asking = true;
            final boolean[] ok = {false};
            SwingUtilities.invokeAndWait(() -> {
                if (frame != null) {
                    frame.setVisible(true);
                    frame.toFront();
                }
                notifyUser(who, "wants to connect");
                ok[0] = confirm(who + " wants to connect",
                        (code.isEmpty() ? "" : "Code: " + code + "\n") + "Accept the connection request?", "Accept", "Decline");
            });
            incomingAsking.set(false);
            asking = false;
            if (!ok[0]) return;
            synchronized (QuickChatDesktop.class) {
                if (connected || sock != null) return;
                sock = s;
                out = o;
            }
            mine = true;
            sendFrame(F_JSON, json("t", "hello_ok", "id", myId, "name", myName).getBytes(StandardCharsets.UTF_8));
            connected = true;
            s.setSoTimeout(20000);                     // both sides ping every 5 s
            peerName = pn.isEmpty() ? ip : pn;
            peerId = pid.isEmpty() ? ip : pid;
            final String loadId = peerId;
            saveChatName(peerId, peerName);
            peerName = nickOr(peerId, peerName);
            SwingUtilities.invokeLater(() -> {
                resetChatUi();
                loadHistory(loadId);
            });
            setStatus("Connected: " + who);
            addLog("Connected to " + who);
            setConnectedUi(true);
            sendMyPhotoSoon();

            while (true) {
                int ty = in.readUnsignedByte();
                int ln = in.readInt();
                if (ln < 0 || ln > MAX_FRAME) throw new IOException("bad frame");
                byte[] p = new byte[ln];
                in.readFully(p);
                if (ty == F_JSON) {
                    Map<String, Object> j = asMap(parse(new String(p, StandardCharsets.UTF_8)));
                    onJson(str(j.get("t")), j);
                } else if (ty == F_DATA && ln >= 8) {
                    onData(readLong(p), p, 8, ln - 8);
                } else if (ty == F_END && ln >= 8) {
                    onEnd(readLong(p));
                }
            }
        } catch (Exception e) {
            if (mine) {
                String m = e instanceof SocketTimeoutException ? "timeout" : String.valueOf(e.getMessage());
                addLog("Disconnected: " + m);
            }
        } finally {
            if (asking) incomingAsking.set(false);
            if (mine) closeAll(s);
            else try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    // ---------------------------------------------------------------- connect
    static void connectTo(String ip, int port) {
        Socket s = null;
        try {
            setStatus("Connecting to " + ip + " ...");
            s = new Socket();
            s.setReceiveBufferSize(1 << 20);
            s.setSendBufferSize(2 << 20);
            s.connect(new InetSocketAddress(ip, port), 6000);
            s.setTcpNoDelay(true);
            try {
                s.setTrafficClass(0x08);              // IPTOS_THROUGHPUT
            } catch (Exception ignored) {
            }
            s.setSoTimeout(60000);                    // user has 60 s to tap Accept on the phone
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 256 * 1024));
            DataOutputStream o = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 256 * 1024));
            sock = s;
            out = o;
            String code = String.format("%04d", new Random().nextInt(10000));
            sendFrame(F_JSON, json("t", "hello", "id", myId, "name", myName, "code", code).getBytes(StandardCharsets.UTF_8));
            setStatus("Waiting for approval (code " + code + ")");
            addLog("Waiting for phone to accept (code " + code + ")...");

            boolean accepted = false;
            while (true) {
                int type = in.readUnsignedByte();
                int len = in.readInt();
                if (len < 0 || len > MAX_FRAME) throw new IOException("bad frame");
                byte[] p = new byte[len];
                in.readFully(p);
                if (type == F_JSON) {
                    Map<String, Object> j = asMap(parse(new String(p, StandardCharsets.UTF_8)));
                    String t = str(j.get("t"));
                    if (!accepted) {
                        if ("hello_ok".equals(t)) {
                            accepted = true;
                            connected = true;
                            s.setSoTimeout(20000);    // phone pings every 5 s
                            String pn = str(j.get("name"));
                            peerName = pn.isEmpty() ? ip : pn;
                            String pid = str(j.get("id"));
                            peerId = pid.isEmpty() ? ip : pid;
                            final String loadId = peerId;
                            saveChatName(peerId, peerName);
                            peerName = nickOr(peerId, peerName);
                            SwingUtilities.invokeLater(() -> {
                                resetChatUi();
                                loadHistory(loadId);
                            });
                            setStatus("Connected: " + (pn.isEmpty() ? ip : pn));
                            addLog("Connected to " + (pn.isEmpty() ? ip : pn));
                            setConnectedUi(true);
                            sendMyPhotoSoon();
                        } else {
                            throw new IOException("Connection declined");
                        }
                    } else {
                        onJson(t, j);
                    }
                } else if (!accepted) {
                    // ignore
                } else if (type == F_DATA && len >= 8) {
                    onData(readLong(p), p, 8, len - 8);
                } else if (type == F_END && len >= 8) {
                    onEnd(readLong(p));
                }
            }
        } catch (Exception e) {
            String m = e instanceof SocketTimeoutException ? "timeout" : String.valueOf(e.getMessage());
            addLog("Disconnected: " + m);
        } finally {
            closeAll(s);
        }
    }

    static void closeAll(Socket s) {
        connected = false;
        try {
            if (s != null) s.close();
        } catch (IOException ignored) {
        }
        if (sock == s || s == null) {
            sock = null;
            out = null;
        }
        for (Long pid : new ArrayList<>(incoming.keySet())) failIncoming(pid);
        for (RxFolder fr : new ArrayList<>(rxFolders.values())) {
            fr.cancelled = true;
            fr.bub.fail();
        }
        rxFolders.clear();
        setConnectedUi(false);
        setStatus("Not connected");
        setProgress(0, "");
    }

    static void disconnect() {
        try {
            if (connected) sendFrame(F_JSON, "{\"t\":\"bye\"}".getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
        Socket s = sock;
        try {
            if (s != null) s.close();
        } catch (IOException ignored) {
        }
    }

    // ---------------------------------------------------------------- receiving
    static void onJson(String t, Map<String, Object> j) {
        try {
            if ("file".equals(t)) {
                Incoming in = new Incoming();
                in.name = safeName(str(j.get("name")));
                in.size = toLong(j.get("size"));
                in.uid = str(j.get("uid"));
                long pid = toLong(j.get("pid"));
                in.bub = addFileBubble(false, in.name, in.size);
                if (!in.uid.isEmpty()) byUid.put(in.uid, in.bub);
                try {
                    saveDir.mkdirs();
                    // NOTE: File.createTempFile needs a prefix of at least 3 chars ("qc" was too short -> every incoming file failed)
                    in.tmp = File.createTempFile("qcrecv", ".part", saveDir);
                    in.os = new BufferedOutputStream(new FileOutputStream(in.tmp), 1 << 20);
                } catch (Exception e) {
                    addLog("Cannot receive " + in.name + ": " + e.getMessage());
                    if (in.tmp != null) in.tmp.delete();
                    if (in.bub != null) in.bub.fail();
                    return;
                }
                incoming.put(pid, in);
                startWriter(in);
                final long cpid = pid;
                if (in.bub != null) in.bub.onCancel = () -> {
                    failIncoming(cpid);
                    sendXcancel(cpid);
                };
                addLog("Receiving: " + in.name);
                if (!in.uid.isEmpty()) sendFrame(F_JSON, json("t", "ack", "u", in.uid).getBytes(StandardCharsets.UTF_8));
            } else if ("text".equals(t)) {
                String uid = str(j.get("uid"));
                addTextBubble(false, str(j.get("text")), uid, null);
                notifyUser(peerName.isEmpty() ? "QuickChat" : peerName, str(j.get("text")));
                if (!uid.isEmpty()) {
                    sendFrame(F_JSON, json("t", "ack", "u", uid).getBytes(StandardCharsets.UTF_8));
                    if (frame.isActive()) sendFrame(F_JSON, ("{\"t\":\"read\",\"u\":[" + q(uid) + "]}").getBytes(StandardCharsets.UTF_8));
                }
            } else if ("folder".equals(t)) {
                onFolderHeader(j);
            } else if ("ffile".equals(t)) {
                onFolderFile(j);
            } else if ("fend".equals(t)) {
                onFolderEnd(j);
            } else if ("fcancel".equals(t)) {
                String cf = str(j.get("fid"));
                onFolderCancel(j);
                cancelledFolders.add(cf);      // phone cancelled a folder I am sending
            } else if ("xcancel".equals(t)) {
                long xp = toLong(j.get("pid"));
                if (sendingPids.contains(xp)) cancelledPids.add(xp);     // phone cancelled a file I am sending
                failIncoming(xp);                                          // ... or one I am receiving
            } else if ("photo".equals(t)) {
                receivePeerPhoto(j);
            } else if ("ack".equals(t)) {
                Bubble b = byUid.get(str(j.get("u")));
                if (b != null) b.setState(1);
            } else if ("read".equals(t)) {
                Object u = j.get("u");
                if (u instanceof List) {
                    for (Object x : (List<?>) u) {
                        Bubble b = byUid.get(str(x));
                        if (b != null) b.setState(2);
                    }
                }
            } else if ("bye".equals(t)) {
                Socket s = sock;
                if (s != null) s.close();
            }
            // ping / ack / read / others: ignored
        } catch (Exception e) {
            addLog("Error: " + e.getMessage());
        }
    }

    /** Disk writer for one incoming file: takes chunks from the queue until END (finish) or ABORT (delete). */
    static void startWriter(final Incoming in) {
        Thread t = new Thread(() -> {
            boolean ok = false;
            try {
                while (true) {
                    Chunk c = in.q.take();
                    if (c == ABORT_MARK) break;
                    if (c == END_MARK) {
                        ok = true;
                        break;
                    }
                    in.os.write(c.b, c.off, c.len);
                }
            } catch (Exception e) {
                addLog("Write error (" + in.name + "): " + e.getMessage());
            }
            in.dead = true;
            try {
                in.os.close();
            } catch (Exception e) {
                ok = false;
            }
            if (in.folder != null) {
                boolean moved = false;
                if (ok) {
                    try {
                        File dest = in.dest;
                        dest.getParentFile().mkdirs();
                        Files.move(in.tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
                        moved = true;
                    } catch (Exception e) {
                        addLog("Save failed: " + e.getMessage());
                    }
                }
                if (!moved) in.tmp.delete();
                folderFileEnded(in.folder, moved);
                return;
            }
            if (ok) {
                try {
                    File dest = uniqueFile(in.name);
                    Files.move(in.tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    addLog("Received: " + dest.getName());
                    if (in.bub != null) in.bub.done(dest);
                    notifyUser(peerName.isEmpty() ? "QuickChat" : peerName, "Sent you a file: " + dest.getName());
                    return;
                } catch (Exception e) {
                    addLog("Save failed: " + e.getMessage());
                }
            }
            in.tmp.delete();
            if (in.bub != null) in.bub.fail();
            addLog("Receive failed: " + in.name);
        }, "qc-write");
        t.setDaemon(true);
        t.start();
    }

    /** Blocks (back-pressure) while the writer is busy; gives up if the writer died. */
    static boolean enqueue(Incoming in, Chunk c) {
        try {
            while (!in.dead) {
                if (in.q.offer(c, 200, TimeUnit.MILLISECONDS)) return true;
            }
        } catch (InterruptedException ignored) {
        }
        return false;
    }

    static void onData(long pid, byte[] b, int off, int len) {
        Incoming in = incoming.get(pid);
        if (in == null) return;
        if (!enqueue(in, new Chunk(b, off, len))) {
            incoming.remove(pid);
            return;
        }
        in.got += len;
        if (in.folder != null) {
            RxFolder fr = in.folder;
            fr.got += len;
            long nowF = System.currentTimeMillis();
            if (fr.total > 0 && nowF - fr.lastP > 200) {
                fr.lastP = nowF;
                fr.bub.setProgress((int) Math.min(99, fr.got * 100 / fr.total), (long) (fr.got / Math.max(0.001, (System.nanoTime() - fr.t0) / 1e9)));
            }
            return;
        }
        long now = System.currentTimeMillis();
        if (in.size > 0 && now - in.last > 200) {
            in.last = now;
            if (in.bub != null) in.bub.setProgress((int) Math.min(99, in.got * 100 / in.size), (long) (in.got / Math.max(0.001, (System.nanoTime() - in.t0) / 1e9)));
        }
    }

    static void onEnd(long pid) {
        Incoming in = incoming.remove(pid);
        if (in == null) return;
        enqueue(in, END_MARK);
    }

    static void failIncoming(long pid) {
        Incoming in = incoming.remove(pid);
        if (in == null) return;
        in.q.clear();
        in.q.offer(ABORT_MARK);
    }

    static File uniqueFile(String name) {
        File f = new File(saveDir, name);
        if (!f.exists()) return f;
        String base = name, ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        for (int i = 1; ; i++) {
            f = new File(saveDir, base + " (" + i + ")" + ext);
            if (!f.exists()) return f;
        }
    }

    static String safeName(String n) {
        n = n.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        if (n.isEmpty() || n.equals(".") || n.equals("..")) n = "file";
        return n;
    }

    // ---------------------------------------------------------------- sending
    static void sendFiles(List<File> files) {
        if (!connected) {
            addLog("Connect to a device first.");
            return;
        }
        for (File f : files) {
            if (f.isDirectory()) {
                sender.execute(() -> sendFolder(f));
                continue;
            }
            if (!f.isFile()) {
                addLog("Skipped (not a file): " + f.getName());
                continue;
            }
            sender.execute(() -> sendOne(f));
        }
    }

    // ---------------------------------------------------------------- folders
    static void showAttachMenu() {
        QcMenu m = new QcMenu();
        m.add(new QcItem("Files", MI_UPLOAD_FILE, false, () -> chooseFiles()));      // Material Icons (outlined): upload_file
        m.add(new QcItem("Folder", MI_FOLDER_UPLOAD, false, () -> chooseFolder()));  // Material Icons (outlined): drive_folder_upload
        m.show(btnAttach, 0, -m.getPreferredSize().height - 4);
    }

    static void chooseFolder() {
        List<File> picked = nativePick(true, false, "Select a folder to send", null);
        if (picked != null) {
            if (!picked.isEmpty() && picked.get(0).isDirectory()) {
                lastBrowseDir = picked.get(0).getParentFile();
                sendFiles(Collections.singletonList(picked.get(0)));
            }
            return;
        }
        // fallback: old Swing dialog
        JFileChooser fc = new JFileChooser(lastBrowseDir != null ? lastBrowseDir : new File(System.getProperty("user.home")));
        fc.setDialogTitle("Select a folder to send");
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        fc.setAcceptAllFileFilterUsed(false);
        if (fc.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) return;
        File d = fc.getSelectedFile();
        if (d == null || !d.isDirectory()) return;
        lastBrowseDir = d.getParentFile();
        sendFiles(Collections.singletonList(d));
    }

    static final Set<String> cancelledFolders = ConcurrentHashMap.newKeySet();

    /** folder -> phone: "folder" header, then every file as "ffile" + data frames + end, then "fend" */
    static void sendFolder(File dir) {
        if (!connected) return;
        final List<File> files = new ArrayList<>();
        final List<String> rels = new ArrayList<>();
        final long[] total = {0};
        try {
            final Path root = dir.toPath();
            Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
                public FileVisitResult visitFile(Path f, java.nio.file.attribute.BasicFileAttributes a) {
                    if (a.isRegularFile()) {
                        files.add(f.toFile());
                        rels.add(root.relativize(f).toString().replace(File.separatorChar, '/'));
                        total[0] += a.size();
                    }
                    return FileVisitResult.CONTINUE;
                }

                public FileVisitResult visitFileFailed(Path f, IOException e) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (Exception e) {
            addLog("Folder read failed: " + e.getMessage());
            return;
        }
        if (files.isEmpty()) {
            addLog("This folder has no files");
            return;
        }
        final String fid = UUID.randomUUID().toString();
        final String name = dir.getName().isEmpty() ? dir.getPath() : dir.getName();
        Bubble bb = addFileBubble(true, name + "/", total[0]);
        bb.uid = fid;
        byUid.put(fid, bb);
        bb.onCancel = () -> cancelledFolders.add(fid);
        bb.fileSizeText = files.size() + (files.size() == 1 ? " file  -  " : " files  -  ") + humanSize(total[0]);
        SwingUtilities.invokeLater(() -> bb.fileSub.setText(bb.fileSizeText));
        int sentFiles = 0, failedFiles = 0;
        try {
            sendFrame(F_JSON, ("{\"t\":\"folder\",\"fid\":" + q(fid) + ",\"name\":" + q(name) + ",\"count\":" + files.size()
                    + ",\"size\":" + total[0] + "}").getBytes(StandardCharsets.UTF_8));
            addLog("Sending folder: " + name);
            long done = 0, last = 0, t0 = System.nanoTime();
            byte[] buf = new byte[13 + CHUNK];
            for (int i = 0; i < files.size(); i++) {
                if (cancelledFolders.remove(fid)) throw new IOException("cancelled");
                File f = files.get(i);
                long pid = ThreadLocalRandom.current().nextLong(1L, 1L << 52);
                String mime = "application/octet-stream";
                try {
                    String m = Files.probeContentType(f.toPath());
                    if (m != null) mime = m;
                } catch (Exception ignored) {
                }
                try (InputStream in = new FileInputStream(f)) {
                    sendFrame(F_JSON, ("{\"t\":\"ffile\",\"fid\":" + q(fid) + ",\"pid\":" + pid + ",\"rel\":" + q(rels.get(i))
                            + ",\"size\":" + f.length() + ",\"mime\":" + q(mime) + "}").getBytes(StandardCharsets.UTF_8));
                    int r;
                    while ((r = in.read(buf, 13, CHUNK)) > 0) {
                        sendChunk(buf, pid, r);
                        done += r;
                        long now = System.currentTimeMillis();
                        if (now - last > 200) {
                            last = now;
                            if (cancelledFolders.contains(fid)) throw new IOException("cancelled");
                            long bps = (long) (done / Math.max(0.001, (System.nanoTime() - t0) / 1e9));
                            bb.setProgress((int) Math.min(99, done * 100 / Math.max(1, total[0])), bps);
                        }
                    }
                    sendEnd(pid);
                    sentFiles++;
                } catch (FileNotFoundException | AccessDeniedException e) {
                    failedFiles++;                      // unreadable file: skip it, the rest still goes
                    sendFrame(F_JSON, ("{\"t\":\"ffile\",\"fid\":" + q(fid) + ",\"pid\":" + pid + ",\"rel\":" + q(rels.get(i))
                            + ",\"size\":0,\"mime\":\"application/octet-stream\"}").getBytes(StandardCharsets.UTF_8));
                    sendEnd(pid);
                    sentFiles++;
                }
            }
            sendFrame(F_JSON, ("{\"t\":\"fend\",\"fid\":" + q(fid) + ",\"sent\":" + sentFiles + "}").getBytes(StandardCharsets.UTF_8));
            bb.done(dir);
            addLog("Sent folder: " + name);
        } catch (Exception e) {
            cancelledFolders.remove(fid);
            try {
                if (connected) sendFrame(F_JSON, ("{\"t\":\"fcancel\",\"fid\":" + q(fid) + "}").getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) {
            }
            bb.fail();
            addLog("Folder failed (" + name + "): " + e.getMessage());
        }
    }

    /** folder coming from the phone */
    static class RxFolder {
        String fid, name;
        File dir;
        long total, got;
        int doneFiles, failed, sentCount = -1;
        boolean cancelled, finished;
        Bubble bub;
        long t0 = System.nanoTime(), lastP;
    }

    static final Map<String, RxFolder> rxFolders = new ConcurrentHashMap<>();

    static File uniqueDir(String name) {
        File f = new File(saveDir, name);
        for (int i = 1; f.exists(); i++) f = new File(saveDir, name + " (" + i + ")");
        return f;
    }

    static void onFolderHeader(Map<String, Object> j) {
        RxFolder fr = new RxFolder();
        fr.fid = str(j.get("fid"));
        if (fr.fid.isEmpty() || rxFolders.containsKey(fr.fid)) return;
        fr.name = safeName(str(j.get("name")));
        fr.total = toLong(j.get("size"));
        fr.dir = uniqueDir(fr.name);
        fr.dir.mkdirs();
        fr.bub = addFileBubble(false, fr.name + "/", fr.total);
        fr.bub.uid = fr.fid;
        long cnt = toLong(j.get("count"));
        fr.bub.fileSizeText = cnt + (cnt == 1 ? " file  -  " : " files  -  ") + humanSize(fr.total);
        final Bubble b = fr.bub;
        SwingUtilities.invokeLater(() -> b.fileSub.setText(b.fileSizeText));
        rxFolders.put(fr.fid, fr);
        final String cfid = fr.fid;
        fr.bub.onCancel = () -> {
            Map<String, Object> cm = new HashMap<>();
            cm.put("fid", cfid);
            onFolderCancel(cm);
            try {
                sendFrame(F_JSON, ("{\"t\":\"fcancel\",\"fid\":" + q(cfid) + "}").getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) {
            }
        };
        addLog("Receiving folder: " + fr.name);
        try {
            sendFrame(F_JSON, json("t", "ack", "u", fr.fid).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    /** safe path inside the folder: every part cleaned, no "..", never outside */
    static File folderTarget(File dir, String rel) {
        File t = dir;
        for (String part : rel.split("/")) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) continue;
            t = new File(t, safeName(part));
        }
        return t.equals(dir) ? new File(dir, "file") : t;
    }

    static void onFolderFile(Map<String, Object> j) throws IOException {
        RxFolder fr = rxFolders.get(str(j.get("fid")));
        if (fr == null || fr.cancelled) return;
        Incoming in = new Incoming();
        in.folder = fr;
        in.name = str(j.get("rel"));
        in.size = toLong(j.get("size"));
        in.dest = folderTarget(fr.dir, in.name);
        long pid = toLong(j.get("pid"));
        saveDir.mkdirs();
        in.tmp = File.createTempFile("qcrecv", ".part", saveDir);
        in.os = new BufferedOutputStream(new FileOutputStream(in.tmp), 1 << 20);
        incoming.put(pid, in);
        startWriter(in);
    }

    static void onFolderEnd(Map<String, Object> j) {
        RxFolder fr = rxFolders.get(str(j.get("fid")));
        if (fr == null) return;
        synchronized (fr) {
            fr.sentCount = (int) toLong(j.get("sent"));
        }
        folderCheckDone(fr);
    }

    static void folderFileEnded(RxFolder fr, boolean ok) {
        synchronized (fr) {
            if (ok) fr.doneFiles++;
            else fr.failed++;
        }
        folderCheckDone(fr);
    }

    static void folderCheckDone(RxFolder fr) {
        synchronized (fr) {
            if (fr.finished || fr.cancelled || fr.sentCount < 0 || fr.doneFiles + fr.failed < fr.sentCount) return;
            fr.finished = true;
        }
        rxFolders.remove(fr.fid);
        if (fr.failed == 0) {
            fr.bub.done(fr.dir);
            addLog("Received folder: " + fr.name);
            notifyUser(peerName.isEmpty() ? "QuickChat" : peerName, "Sent you a folder: " + fr.name);
        } else {
            fr.bub.done(fr.dir);          // what arrived stays on disk
            addLog(fr.failed + " file(s) of \"" + fr.name + "\" failed");
        }
    }

    static void onFolderCancel(Map<String, Object> j) {
        RxFolder fr = rxFolders.remove(str(j.get("fid")));
        if (fr == null) return;
        fr.cancelled = true;
        for (Long pid : new ArrayList<>(incoming.keySet())) {
            Incoming in = incoming.get(pid);
            if (in != null && in.folder == fr) failIncoming(pid);
        }
        fr.bub.fail();
    }

    static final int CHUNK = 256 * 1024;

    /** ids of the files I am sending right now / the ones cancelled (by me or by the phone) */
    static final Set<Long> sendingPids = ConcurrentHashMap.newKeySet();
    static final Set<Long> cancelledPids = ConcurrentHashMap.newKeySet();

    static void sendXcancel(long pid) {
        try {
            if (connected) sendFrame(F_JSON, ("{\"t\":\"xcancel\",\"pid\":" + pid + "}").getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    static class Blk {
        final byte[] buf = new byte[13 + CHUNK];
        int n;
    }


    static void sendOne(File f) {
        if (!connected) return;
        long pid = ThreadLocalRandom.current().nextLong(1L, 1L << 52);
        String mime = "application/octet-stream";
        try {
            String m = Files.probeContentType(f.toPath());
            if (m != null) mime = m;
        } catch (Exception ignored) {
        }
        final Bubble[] bb = new Bubble[1];
        try (InputStream in = new FileInputStream(f)) {
            long size = f.length();
            String uid = UUID.randomUUID().toString();
            bb[0] = addFileBubble(true, f.getName(), size);
            bb[0].uid = uid;
            byUid.put(uid, bb[0]);
            sendingPids.add(pid);
            final long spid = pid;
            bb[0].onCancel = () -> {
                cancelledPids.add(spid);
                sendXcancel(spid);
            };
            String header = "{\"t\":\"file\",\"pid\":" + pid + ",\"name\":" + q(f.getName()) + ",\"mime\":" + q(mime)
                    + ",\"size\":" + size + ",\"voice\":false,\"uid\":" + q(uid) + "}";
            sendFrame(F_JSON, header.getBytes(StandardCharsets.UTF_8));
            addLog("Sending: " + f.getName());
            long done = 0, last = 0, t0 = System.nanoTime();
            int r;
            // disk read runs ahead in its own thread, so disk and network work at the same time
            final BlockingQueue<Blk> free = new ArrayBlockingQueue<>(8), full = new ArrayBlockingQueue<>(8);
            for (int i = 0; i < 4; i++) free.add(new Blk());
            final InputStream fin = in;
            Thread rd = new Thread(() -> {
                try {
                    while (true) {
                        Blk b = free.take();
                        try {
                            b.n = fin.read(b.buf, 13, CHUNK);
                        } catch (IOException e) {
                            b.n = -2;
                        }
                        full.put(b);
                        if (b.n <= 0) return;
                    }
                } catch (InterruptedException ignored) {
                }
            }, "qc-read");
            rd.setDaemon(true);
            rd.start();
            try {
                while (true) {
                    Blk b = full.take();
                    if (cancelledPids.contains(pid)) throw new IOException("cancelled");
                    if (b.n == -2) throw new IOException("file read error");
                    if (b.n <= 0) break;
                    r = b.n;
                    sendChunk(b.buf, pid, r);
                    free.put(b);
                    done += r;
                long now = System.currentTimeMillis();
                if (size > 0 && now - last > 200) {
                    last = now;
                    long bps = (long) (done / Math.max(0.001, (System.nanoTime() - t0) / 1e9));
                    bb[0].setProgress((int) Math.min(99, done * 100 / size), bps);
                }
                }
            } finally {
                rd.interrupt();
            }
            sendEnd(pid);
            bb[0].done(f);
            addLog("Sent: " + f.getName());
        } catch (Exception e) {
            if (bb[0] != null) bb[0].fail();
            addLog("Send failed (" + f.getName() + "): " + e.getMessage());
        } finally {
            sendingPids.remove(pid);
            cancelledPids.remove(pid);
        }
    }

    /** buf[13..13+r) already holds the file bytes; fill the 13 byte frame header and write once */
    static void sendChunk(byte[] buf, long pid, int r) throws IOException {
        DataOutputStream o = out;
        if (o == null) throw new IOException("not connected");
        int len = 8 + r;
        buf[0] = (byte) F_DATA;
        buf[1] = (byte) (len >>> 24);
        buf[2] = (byte) (len >>> 16);
        buf[3] = (byte) (len >>> 8);
        buf[4] = (byte) len;
        for (int i = 0; i < 8; i++) buf[5 + i] = (byte) (pid >>> (56 - 8 * i));
        synchronized (o) {
            o.write(buf, 0, 13 + r);
            o.flush();
        }
    }

    // ---------------------------------------------------------------- framing
    static void sendFrame(int type, byte[] p) throws IOException {
        DataOutputStream o = out;
        if (o == null) throw new IOException("not connected");
        synchronized (o) {
            o.writeByte(type);
            o.writeInt(p.length);
            o.write(p);
            o.flush();
        }
    }

    static void sendData(long pid, byte[] b, int len) throws IOException {
        DataOutputStream o = out;
        if (o == null) throw new IOException("not connected");
        synchronized (o) {
            o.writeByte(F_DATA);
            o.writeInt(8 + len);
            o.writeLong(pid);
            o.write(b, 0, len);
            o.flush();
        }
    }

    static void sendEnd(long pid) throws IOException {
        DataOutputStream o = out;
        if (o == null) throw new IOException("not connected");
        synchronized (o) {
            o.writeByte(F_END);
            o.writeInt(8);
            o.writeLong(pid);
            o.flush();
        }
    }

    static long readLong(byte[] b) {
        long v = 0;
        for (int i = 0; i < 8; i++) v = (v << 8) | (b[i] & 0xffL);
        return v;
    }

    // ---------------------------------------------------------------- tiny JSON
    static String q(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    /** json("a","b","c","d") -> {"a":"b","c":"d"} (string values only) */
    static String json(String... kv) {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i + 1 < kv.length; i += 2) {
            if (i > 0) sb.append(',');
            sb.append(q(kv[i])).append(':').append(q(kv[i + 1]));
        }
        return sb.append('}').toString();
    }

    static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    static long toLong(Object o) {
        if (o instanceof Number) return ((Number) o).longValue();
        try {
            return Long.parseLong(str(o));
        } catch (Exception e) {
            return 0;
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : new HashMap<>();
    }

    static Object parse(String s) {
        return val(s, new int[]{0});
    }

    static void ws(String s, int[] i) {
        while (i[0] < s.length() && Character.isWhitespace(s.charAt(i[0]))) i[0]++;
    }

    static Object val(String s, int[] i) {
        ws(s, i);
        char c = s.charAt(i[0]);
        if (c == '{') {
            i[0]++;
            Map<String, Object> m = new HashMap<>();
            ws(s, i);
            if (s.charAt(i[0]) == '}') {
                i[0]++;
                return m;
            }
            while (true) {
                ws(s, i);
                String k = readStr(s, i);
                ws(s, i);
                i[0]++;                               // ':'
                m.put(k, val(s, i));
                ws(s, i);
                if (s.charAt(i[0]++) == '}') break;   // ',' or '}'
            }
            return m;
        }
        if (c == '[') {
            i[0]++;
            List<Object> l = new ArrayList<>();
            ws(s, i);
            if (s.charAt(i[0]) == ']') {
                i[0]++;
                return l;
            }
            while (true) {
                l.add(val(s, i));
                ws(s, i);
                if (s.charAt(i[0]++) == ']') break;
            }
            return l;
        }
        if (c == '"') return readStr(s, i);
        int st = i[0];
        while (i[0] < s.length() && ",}] \t\r\n".indexOf(s.charAt(i[0])) < 0) i[0]++;
        String tok = s.substring(st, i[0]);
        if (tok.equals("true")) return Boolean.TRUE;
        if (tok.equals("false")) return Boolean.FALSE;
        if (tok.equals("null")) return null;
        try {
            if (tok.contains(".") || tok.contains("e") || tok.contains("E")) return Double.parseDouble(tok);
            return Long.parseLong(tok);
        } catch (Exception e) {
            return tok;
        }
    }

    static String readStr(String s, int[] i) {
        i[0]++;                                       // opening quote
        StringBuilder sb = new StringBuilder();
        while (i[0] < s.length()) {
            char c = s.charAt(i[0]++);
            if (c == '"') break;
            if (c == '\\') {
                char n = s.charAt(i[0]++);
                switch (n) {
                    case 'n': sb.append('\n'); break;
                    case 't': sb.append('\t'); break;
                    case 'r': sb.append('\r'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'u':
                        sb.append((char) Integer.parseInt(s.substring(i[0], i[0] + 4), 16));
                        i[0] += 4;
                        break;
                    default: sb.append(n);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
