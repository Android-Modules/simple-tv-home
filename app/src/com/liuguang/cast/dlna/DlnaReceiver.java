package com.liuguang.cast.dlna;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static com.liuguang.cast.dlna.DlnaTransport.AV_TRANSPORT;
import static com.liuguang.cast.dlna.DlnaTransport.CONNECTION_MANAGER;
import static com.liuguang.cast.dlna.DlnaTransport.DEVICE;
import static com.liuguang.cast.dlna.DlnaTransport.tag;

public final class DlnaReceiver implements Closeable {
    public interface LanAddresses {
        List<Inet4Address> current();
    }

    private static final int SSDP_PORT = 1900;
    private static final String SERVER = "Android UPnP/1.0 Liuguang/1.0";
    private static final String CACHE = "CACHE-CONTROL: max-age=180\r\n";
    private static final String DESCRIPTION = "/description.xml";
    private static final int MAX_HEADERS = 8192;
    private static final int MAX_BODY = 65536;

    private final Map<String, String> advertisements = new LinkedHashMap<>();
    private final String description;
    private final DlnaTransport transport;
    private final LanAddresses lanAddresses;
    private final InetSocketAddress group;
    private final MulticastSocket discovery;
    private final ServerSocket http;
    private volatile List<InterfaceAddress> links = Collections.emptyList();

    public DlnaReceiver(String name, UUID id, int port, LanAddresses lanAddresses,
                        DlnaTransport transport) throws IOException {
        this.lanAddresses = lanAddresses;
        this.transport = transport;
        String udn = "uuid:" + id;
        advertisements.put(udn, udn);
        for (String target : new String[]{"upnp:rootdevice", DEVICE, AV_TRANSPORT, CONNECTION_MANAGER}) {
            advertisements.put(target, udn + "::" + target);
        }
        description = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<root xmlns=\"urn:schemas-upnp-org:device-1-0\">"
                + "<specVersion><major>1</major><minor>0</minor></specVersion><device>"
                + tag("deviceType", DEVICE) + tag("friendlyName", name) + tag("manufacturer", "Liuguang")
                + tag("modelName", "Liuguang Media Renderer") + tag("UDN", udn)
                + "<serviceList>" + describeService("AVTransport", AV_TRANSPORT)
                + describeService("ConnectionManager", CONNECTION_MANAGER) + "</serviceList></device></root>";

        group = new InetSocketAddress(InetAddress.getByName("239.255.255.250"), SSDP_PORT);
        discovery = new MulticastSocket(null);
        http = new ServerSocket();
        try {
            discovery.setReuseAddress(true);
            discovery.bind(new InetSocketAddress(SSDP_PORT));
            discovery.setSoTimeout(1000);
            discovery.setTimeToLive(2);
            http.setReuseAddress(true);
            http.bind(new InetSocketAddress(port));
        } catch (IOException | RuntimeException error) {
            close();
            throw error;
        }
        new Thread(this::discover, "DlnaDiscovery").start();
        new Thread(this::serveHttp, "DlnaHttp").start();
    }

    public int port() {
        return http.getLocalPort();
    }

    @Override public void close() {
        discovery.close();
        try { http.close(); } catch (IOException ignored) {}
    }

    private void discover() {
        HashSet<NetworkInterface> joined = new HashSet<>();
        DatagramPacket request = new DatagramPacket(new byte[4096], 4096);
        long nextRefresh = System.nanoTime();
        long nextNotice = nextRefresh;
        while (!discovery.isClosed()) {
            try {
                long now = System.nanoTime();
                if (now >= nextRefresh) {
                    List<InterfaceAddress> current = refreshLinks(joined);
                    if (!current.equals(links)) nextNotice = now;
                    links = current;
                    nextRefresh = now + 2_000_000_000L;
                }
                if (now >= nextNotice) {
                    notifyDevices();
                    nextNotice = now + 60_000_000_000L;
                }
                request.setLength(request.getData().length);
                discovery.receive(request);
                respondToSearch(request);
            } catch (SocketTimeoutException ignored) {
                // Periodically check for network changes even while the LAN is idle.
            } catch (IOException | SecurityException ignored) {
                // A link can disappear between receive and send.
            }
        }
    }

    private List<InterfaceAddress> refreshLinks(HashSet<NetworkInterface> joined) throws IOException {
        List<InterfaceAddress> current = new ArrayList<>();
        HashSet<NetworkInterface> interfaces = new HashSet<>();
        for (Inet4Address address : lanAddresses.current()) {
            NetworkInterface link = NetworkInterface.getByInetAddress(address);
            if (link == null) continue;
            for (InterfaceAddress candidate : link.getInterfaceAddresses()) {
                if (address.equals(candidate.getAddress())) current.add(candidate);
            }
            interfaces.add(link);
            if (joined.contains(link)) continue;
            try {
                discovery.joinGroup(group, link);
                joined.add(link);
            } catch (IOException ignored) {
                // Keep unicast discovery available and retry the multicast join.
            }
        }
        for (NetworkInterface link : new HashSet<>(joined)) {
            if (interfaces.contains(link)) continue;
            try { discovery.leaveGroup(group, link); } catch (IOException ignored) {}
            joined.remove(link);
        }
        return current;
    }

    private void notifyDevices() {
        for (InterfaceAddress link : links) {
            try {
                NetworkInterface network = NetworkInterface.getByInetAddress(link.getAddress());
                if (network == null) continue;
                discovery.setNetworkInterface(network);
                for (Map.Entry<String, String> entry : advertisements.entrySet()) {
                    send("NOTIFY * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nNTS: ssdp:alive\r\n" + CACHE
                            + "NT: " + entry.getKey() + "\r\nUSN: " + entry.getValue()
                            + "\r\nSERVER: " + SERVER + "\r\nLOCATION: " + location(link) + "\r\n\r\n", group);
                }
            } catch (IOException ignored) {
                // M-SEARCH replies still work if this interface cannot send advertisements.
            }
        }
    }

    private void respondToSearch(DatagramPacket request) throws IOException {
        InterfaceAddress link = localLink(request.getAddress());
        if (link == null) return;
        String[] lines = new String(request.getData(), request.getOffset(), request.getLength(),
                StandardCharsets.US_ASCII).split("\r?\n");
        if (lines.length == 0 || !"M-SEARCH * HTTP/1.1".equalsIgnoreCase(lines[0])) return;
        Map<String, String> headers = new HashMap<>();
        for (int i = 1; i < lines.length; i++) putHeader(headers, lines[i]);
        if (!"\"ssdp:discover\"".equalsIgnoreCase(headers.get("man"))) return;
        String target = headers.get("st");
        for (Map.Entry<String, String> entry : advertisements.entrySet()) {
            if (!"ssdp:all".equalsIgnoreCase(target) && !entry.getKey().equalsIgnoreCase(target)) continue;
            send("HTTP/1.1 200 OK\r\n" + CACHE + "EXT:\r\nST: " + entry.getKey() + "\r\nUSN: "
                    + entry.getValue() + "\r\nSERVER: " + SERVER + "\r\nLOCATION: " + location(link)
                    + "\r\n\r\n", (InetSocketAddress) request.getSocketAddress());
        }
    }

    private void send(String message, InetSocketAddress destination) throws IOException {
        byte[] bytes = message.getBytes(StandardCharsets.US_ASCII);
        discovery.send(new DatagramPacket(bytes, bytes.length, destination));
    }

    private String location(InterfaceAddress link) {
        return "http://" + link.getAddress().getHostAddress() + ":" + port() + DESCRIPTION;
    }

    private InterfaceAddress localLink(InetAddress peer) {
        if (!(peer instanceof Inet4Address)) return null;
        byte[] remote = peer.getAddress();
        for (InterfaceAddress link : links) {
            int bits = link.getNetworkPrefixLength();
            if (bits <= 0 || bits > 32 || peer.equals(link.getAddress()) || peer.equals(link.getBroadcast())) continue;
            byte[] local = link.getAddress().getAddress();
            int i = 0;
            while (bits > 0) {
                if (((local[i] ^ remote[i]) & 0xff) >> Math.max(0, 8 - bits) != 0) break;
                i++;
                bits -= 8;
            }
            if (bits <= 0) return link;
        }
        return null;
    }

    private void serveHttp() {
        while (!http.isClosed()) {
            try (Socket client = http.accept()) {
                if (localLink(client.getInetAddress()) != null) {
                    client.setSoTimeout(2500);
                    handleHttp(client);
                }
            } catch (IOException ignored) {
                // Disconnects and incomplete requests are confined to this connection.
            }
        }
    }

    private void handleHttp(Socket client) throws IOException {
        DataInputStream input = new DataInputStream(new BufferedInputStream(client.getInputStream()));
        String[] start = readLine(input, MAX_HEADERS).split(" ");
        if (start.length != 3 || !start[2].startsWith("HTTP/1.")) return;
        Map<String, String> headers = new HashMap<>();
        int remaining = MAX_HEADERS;
        while (true) {
            String line = readLine(input, remaining);
            if (line.isEmpty()) break;
            remaining -= line.length() + 2;
            putHeader(headers, line);
        }
        OutputStream output = client.getOutputStream();
        String method = start[0];
        String path = start[1];
        if ("GET".equals(method) || "HEAD".equals(method)) {
            String document = switch (path) {
                case DESCRIPTION -> description;
                case "/AVTransport.xml" -> DlnaServiceDescriptions.AV_TRANSPORT_XML;
                case "/ConnectionManager.xml" -> DlnaServiceDescriptions.CONNECTION_MANAGER_XML;
                default -> null;
            };
            write(output, document == null ? 404 : 200, document, "HEAD".equals(method));
        } else if ("POST".equals(method)) {
            String service = switch (path) {
                case "/control/AVTransport" -> AV_TRANSPORT;
                case "/control/ConnectionManager" -> CONNECTION_MANAGER;
                default -> null;
            };
            if (service == null) {
                write(output, 404, null, false);
                return;
            }
            int length;
            try {
                length = Integer.parseInt(headers.get("content-length"));
            } catch (NumberFormatException error) {
                length = 0;
            }
            if (length <= 0 || length > MAX_BODY || headers.containsKey("transfer-encoding")) {
                write(output, 400, null, false);
                return;
            }
            byte[] body = new byte[length];
            input.readFully(body);
            DlnaTransport.Response result = transport.control(service, headers.get("soapaction"),
                    new String(body, StandardCharsets.UTF_8), client.getInetAddress());
            write(output, result.status(), result.xml(), false);
        } else {
            write(output, "SUBSCRIBE".equals(method) || "UNSUBSCRIBE".equals(method) ? 412 : 405, null, false);
        }
    }

    private static String readLine(DataInputStream input, int limit) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        for (int i = 0; i < limit; i++) {
            int value = input.readUnsignedByte();
            if (value == '\n') return new String(data.toByteArray(), StandardCharsets.US_ASCII);
            if (value != '\r') data.write(value);
        }
        throw new IOException("Oversized HTTP headers");
    }

    private static void putHeader(Map<String, String> headers, String line) {
        int separator = line.indexOf(':');
        if (separator > 0) {
            String name = line.substring(0, separator).trim().toLowerCase(Locale.ROOT);
            if (!headers.containsKey(name)) headers.put(name, line.substring(separator + 1).trim());
        }
    }

    private static void write(OutputStream output, int status, String document, boolean head) throws IOException {
        String reason = switch (status) {
            case 200 -> "OK";
            case 400 -> "Bad Request";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 412 -> "Precondition Failed";
            default -> "Internal Server Error";
        };
        byte[] body = document == null ? new byte[0] : document.getBytes(StandardCharsets.UTF_8);
        output.write(("HTTP/1.1 " + status + " " + reason + "\r\nSERVER: " + SERVER
                + "\r\nContent-Type: text/xml; charset=\"utf-8\"\r\nContent-Length: " + body.length
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        if (!head) output.write(body);
        output.flush();
    }

    private static String describeService(String name, String type) {
        return "<service>" + tag("serviceType", type) + tag("serviceId", "urn:upnp-org:serviceId:" + name)
                + tag("SCPDURL", "/" + name + ".xml") + tag("controlURL", "/control/" + name)
                + tag("eventSubURL", "/event/" + name) + "</service>";
    }
}
