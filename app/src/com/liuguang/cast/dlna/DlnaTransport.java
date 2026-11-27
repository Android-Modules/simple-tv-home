package com.liuguang.cast.dlna;

import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

import java.io.StringReader;
import java.net.InetAddress;
import java.net.URI;
import java.util.Locale;

import javax.xml.parsers.DocumentBuilderFactory;

public final class DlnaTransport {
    static final String DEVICE = "urn:schemas-upnp-org:device:MediaRenderer:1";
    static final String AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1";
    static final String CONNECTION_MANAGER = "urn:schemas-upnp-org:service:ConnectionManager:1";
    private static final String SOAP = "http://schemas.xmlsoap.org/soap/envelope/";
    private static final String SINK = "http-get:*:video/mp4:*,http-get:*:video/mpeg:*,"
            + "http-get:*:application/vnd.apple.mpegurl:*,http-get:*:*:*";

    public interface Player {
        void open(long session, URI media, long positionMs, InetAddress peer);
        void setPlaying(long session, boolean playing);
        void seek(long session, long positionMs);
        void close(long session);
    }

    public enum State { NO_MEDIA_PRESENT, STOPPED, TRANSITIONING, PLAYING, PAUSED_PLAYBACK }

    record Response(int status, String xml) {}

    private final Player player;
    private InetAddress owner;
    private URI media;
    private String metadata = "";
    private long session;
    private boolean active;
    private boolean failed;
    private State state = State.NO_MEDIA_PRESENT;
    private long positionMs;
    private long durationMs;

    public DlnaTransport(Player player) {
        this.player = player;
    }

    public synchronized boolean isActive(long session) {
        return active && this.session == session;
    }

    public synchronized void progress(long session, State state, long positionMs, long durationMs) {
        if (!isActive(session)) return;
        this.state = state;
        this.positionMs = positionMs;
        this.durationMs = durationMs;
    }

    public synchronized void ended(long session, boolean failed) {
        if (!isActive(session)) return;
        resetPlayback();
        this.failed = failed;
    }

    Response control(String service, String soapAction, String data, InetAddress peer) {
        if (soapAction == null) return fault(401);
        String[] action = soapAction.replace("\"", "").trim().split("#", 2);
        if (action.length != 2 || !service.equals(action[0])) return fault(401);
        try {
            Element request = parseAction(service, action[1], data);
            String response = service.equals(AV_TRANSPORT)
                    ? transport(action[1], request, peer) : connection(action[1], request);
            return new Response(200, envelope("<u:" + action[1] + "Response xmlns:u=\"" + service + "\">"
                    + response + "</u:" + action[1] + "Response>"));
        } catch (Fault error) {
            return fault(error.code);
        }
    }

    private synchronized String transport(String action, Element args, InetAddress peer) throws Fault {
        if (!"0".equals(argument(args, "InstanceID"))) throw new Fault(718);
        switch (action) {
            case "SetAVTransportURI" -> {
                String location = argument(args, "CurrentURI").trim();
                URI newMedia = location.isEmpty() ? null : mediaUri(location);
                String newMetadata = argument(args, "CurrentURIMetaData");
                if (active) {
                    requireOwner(peer);
                    player.close(session);
                }
                media = newMedia;
                metadata = newMetadata;
                owner = peer;
                resetPlayback();
            }
            case "Play" -> {
                if (!"1".equals(argument(args, "Speed"))) throw new Fault(717);
                requireMedia(peer);
                if (active) {
                    player.setPlaying(session, true);
                } else {
                    active = true;
                    failed = false;
                    state = State.TRANSITIONING;
                    player.open(++session, media, positionMs, peer);
                }
            }
            case "Pause" -> {
                requireMedia(peer);
                if (!active) throw new Fault(701);
                player.setPlaying(session, false);
            }
            case "Stop" -> {
                if (media != null) requireOwner(peer);
                if (active) player.close(session);
                resetPlayback();
            }
            case "Seek" -> {
                requireMedia(peer);
                String unit = argument(args, "Unit");
                if (!"REL_TIME".equals(unit) && !"ABS_TIME".equals(unit)) throw new Fault(710);
                positionMs = parseTime(argument(args, "Target"));
                if (active) player.seek(session, positionMs);
            }
            case "GetTransportInfo" -> {
                return tag("CurrentTransportState", state.name())
                        + tag("CurrentTransportStatus", failed ? "ERROR_OCCURRED" : "OK") + tag("CurrentSpeed", "1");
            }
            case "GetPositionInfo" -> {
                String time = formatTime(positionMs);
                return tag("Track", media == null ? "0" : "1") + tag("TrackDuration", formatTime(durationMs))
                        + tag("TrackMetaData", metadataFor(peer)) + tag("TrackURI", uriFor(peer))
                        + tag("RelTime", time) + tag("AbsTime", time)
                        + tag("RelCount", "2147483647") + tag("AbsCount", "2147483647");
            }
            case "GetMediaInfo" -> {
                return tag("NrTracks", media == null ? "0" : "1") + tag("MediaDuration", formatTime(durationMs))
                        + tag("CurrentURI", uriFor(peer)) + tag("CurrentURIMetaData", metadataFor(peer))
                        + tag("NextURI", "") + tag("NextURIMetaData", "") + tag("PlayMedium", "NETWORK")
                        + tag("RecordMedium", "NOT_IMPLEMENTED") + tag("WriteStatus", "NOT_IMPLEMENTED");
            }
            case "GetCurrentTransportActions" -> {
                return tag("Actions", media == null ? "" : (active ? "Play,Pause,Stop,Seek" : "Play,Seek"));
            }
            default -> throw new Fault(401);
        }
        return "";
    }

    private static String connection(String action, Element args) throws Fault {
        return switch (action) {
            case "GetProtocolInfo" -> tag("Source", "") + tag("Sink", SINK);
            case "GetCurrentConnectionIDs" -> tag("ConnectionIDs", "0");
            case "GetCurrentConnectionInfo" -> {
                if (!"0".equals(argument(args, "ConnectionID"))) throw new Fault(706);
                yield tag("RcsID", "-1") + tag("AVTransportID", "0") + tag("ProtocolInfo", SINK)
                        + tag("PeerConnectionManager", "") + tag("PeerConnectionID", "-1")
                        + tag("Direction", "Input") + tag("Status", "OK");
            }
            default -> throw new Fault(401);
        };
    }

    private void resetPlayback() {
        active = false;
        failed = false;
        state = media == null ? State.NO_MEDIA_PRESENT : State.STOPPED;
        positionMs = 0;
        durationMs = 0;
    }

    private void requireOwner(InetAddress peer) throws Fault {
        if (!peer.equals(owner)) throw new Fault(705);
    }

    private void requireMedia(InetAddress peer) throws Fault {
        if (media == null) throw new Fault(702);
        requireOwner(peer);
    }

    private String uriFor(InetAddress peer) {
        return media != null && peer.equals(owner) ? media.toASCIIString() : "";
    }

    private String metadataFor(InetAddress peer) {
        return media != null && peer.equals(owner) ? metadata : "";
    }

    private static URI mediaUri(String location) throws Fault {
        try {
            URI uri = URI.create(location);
            String host = uri.getHost();
            if (host == null || uri.getUserInfo() != null || uri.getFragment() != null
                    || uri.getPort() == 0 || uri.getPort() > 65535) throw new Fault(714);
            if ("https".equalsIgnoreCase(uri.getScheme())) return uri;
            // Bilibili's DLNA sender also issues signed MP4 URLs over HTTP.
            String domain = host.toLowerCase(Locale.ROOT);
            if ("http".equalsIgnoreCase(uri.getScheme()) && (domain.equals("bilivideo.com")
                    || domain.endsWith(".bilivideo.com") || domain.equals("bilivideo.cn")
                    || domain.endsWith(".bilivideo.cn"))) return uri;
        } catch (IllegalArgumentException error) {
            throw new Fault(714);
        }
        throw new Fault(714);
    }

    private static Element parseAction(String service, String action, String data) throws Fault {
        if (data.contains("<!DOCTYPE")) throw new Fault(402);
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            Element envelope = factory.newDocumentBuilder().parse(new InputSource(new StringReader(data)))
                    .getDocumentElement();
            Element body = child(envelope, "Body");
            Element request = body == null ? null : child(body, action);
            if (!"Envelope".equals(envelope.getLocalName()) || !SOAP.equals(envelope.getNamespaceURI())
                    || body == null || !SOAP.equals(body.getNamespaceURI())
                    || request == null || !service.equals(request.getNamespaceURI())) throw new Fault(402);
            return request;
        } catch (Exception error) {
            throw new Fault(402);
        }
    }

    private static Element child(Element parent, String name) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && name.equals(element.getLocalName())) return element;
        }
        return null;
    }

    private static String argument(Element request, String name) throws Fault {
        Element element = child(request, name);
        if (element == null) throw new Fault(402);
        return element.getTextContent();
    }

    private static long parseTime(String value) throws Fault {
        if (!value.matches("[0-9]{1,4}:[0-5][0-9]:[0-5][0-9](\\.[0-9]{1,3})?")) throw new Fault(711);
        String[] fields = value.split(":");
        return Long.parseLong(fields[0]) * 3_600_000L + Long.parseLong(fields[1]) * 60_000L
                + Math.round(Double.parseDouble(fields[2]) * 1_000);
    }

    private static String formatTime(long millis) {
        long seconds = Math.max(millis, 0) / 1000;
        return String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, (seconds / 60) % 60, seconds % 60);
    }

    static String tag(String name, String value) {
        return "<" + name + ">" + value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                + "</" + name + ">";
    }

    private static String envelope(String body) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<s:Envelope xmlns:s=\"" + SOAP + "\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body>" + body + "</s:Body></s:Envelope>";
    }

    private static Response fault(int code) {
        String description = switch (code) {
            case 401 -> "Invalid Action";
            case 402 -> "Invalid Args";
            case 701 -> "Transition not available";
            case 702 -> "No contents";
            case 705 -> "Transport is locked";
            case 706 -> "Invalid connection reference";
            case 710 -> "Seek mode not supported";
            case 711 -> "Illegal seek target";
            case 714 -> "Illegal MIME-type";
            case 717 -> "Play speed not supported";
            case 718 -> "Invalid InstanceID";
            default -> "Action Failed";
        };
        return new Response(500, envelope("<s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring>"
                + "<detail><UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\">"
                + tag("errorCode", Integer.toString(code)) + tag("errorDescription", description)
                + "</UPnPError></detail></s:Fault>"));
    }

    private static final class Fault extends Exception {
        private static final long serialVersionUID = 1L;
        final int code;

        Fault(int code) {
            this.code = code;
        }
    }
}
