package com.liuguang.cast.dlna;

import java.util.LinkedHashMap;
import java.util.Map;

import static com.liuguang.cast.dlna.DlnaTransport.tag;

final class DlnaServiceDescriptions {
    static final String AV_TRANSPORT_XML = transport();
    static final String CONNECTION_MANAGER_XML = connectionManager();

    private DlnaServiceDescriptions() {}

    private static String transport() {
        Service service = new Service();
        service.action("SetAVTransportURI", "InstanceID", "CurrentURI:AVTransportURI:uri",
                "CurrentURIMetaData:AVTransportURIMetaData:string").end();
        service.action("Play", "InstanceID", "Speed:TransportPlaySpeed:string").end();
        service.action("Pause", "InstanceID").end();
        service.action("Stop", "InstanceID").end();
        service.action("Seek", "InstanceID", "Unit:SeekMode:string", "Target:SeekTarget:string").end();
        service.action("GetTransportInfo", "InstanceID").outputs("CurrentTransportState:TransportState:string",
                "CurrentTransportStatus:TransportStatus:string", "CurrentSpeed:TransportPlaySpeed:string").end();
        service.action("GetPositionInfo", "InstanceID").outputs("Track:CurrentTrack:ui4",
                "TrackDuration:CurrentTrackDuration:string", "TrackMetaData:CurrentTrackMetaData:string",
                "TrackURI:CurrentTrackURI:uri", "RelTime:RelativeTimePosition:string",
                "AbsTime:AbsoluteTimePosition:string", "RelCount:RelativeCounterPosition:i4",
                "AbsCount:AbsoluteCounterPosition:i4").end();
        service.action("GetMediaInfo", "InstanceID").outputs("NrTracks:NumberOfTracks:ui4",
                "MediaDuration:CurrentMediaDuration:string", "CurrentURI:AVTransportURI:uri",
                "CurrentURIMetaData:AVTransportURIMetaData:string", "NextURI:NextAVTransportURI:uri",
                "NextURIMetaData:NextAVTransportURIMetaData:string", "PlayMedium:PlaybackStorageMedium:string",
                "RecordMedium:RecordStorageMedium:string", "WriteStatus:RecordMediumWriteStatus:string").end();
        service.action("GetCurrentTransportActions", "InstanceID")
                .outputs("Actions:CurrentTransportActions:string").end();
        return service.xml();
    }

    private static String connectionManager() {
        Service service = new Service();
        service.action("GetProtocolInfo").outputs("Source:SourceProtocolInfo:string", "Sink:SinkProtocolInfo:string").end();
        service.action("GetCurrentConnectionIDs").outputs("ConnectionIDs:CurrentConnectionIDs:string").end();
        service.action("GetCurrentConnectionInfo", "ConnectionID:A_ARG_TYPE_ConnectionID:i4").outputs(
                "RcsID:A_ARG_TYPE_RcsID:i4", "AVTransportID:A_ARG_TYPE_AVTransportID:i4",
                "ProtocolInfo:A_ARG_TYPE_ProtocolInfo:string", "PeerConnectionManager:A_ARG_TYPE_ConnectionManager:string",
                "PeerConnectionID:A_ARG_TYPE_ConnectionID:i4", "Direction:A_ARG_TYPE_Direction:string",
                "Status:A_ARG_TYPE_ConnectionStatus:string").end();
        return service.xml();
    }

    private static final class Service {
        private final StringBuilder actions = new StringBuilder();
        private final Map<String, String> variables = new LinkedHashMap<>();

        Service action(String name, String... inputs) {
            actions.append("<action>").append(tag("name", name));
            actions.append("<argumentList>");
            append("in", inputs);
            return this;
        }

        Service outputs(String... outputs) {
            append("out", outputs);
            return this;
        }

        void end() {
            actions.append("</argumentList></action>");
        }

        private void append(String direction, String[] arguments) {
            for (String argument : arguments) {
                String[] fields = "InstanceID".equals(argument)
                        ? new String[]{"InstanceID", "A_ARG_TYPE_InstanceID", "ui4"} : argument.split(":");
                actions.append("<argument>").append(tag("name", fields[0])).append(tag("direction", direction))
                        .append(tag("relatedStateVariable", fields[1])).append("</argument>");
                variables.put(fields[1], fields[2]);
            }
        }

        String xml() {
            StringBuilder scpd = new StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                    + "<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\"><specVersion><major>1</major><minor>0</minor>"
                    + "</specVersion><actionList>");
            scpd.append(actions).append("</actionList><serviceStateTable>");
            for (Map.Entry<String, String> variable : variables.entrySet()) {
                scpd.append("<stateVariable sendEvents=\"no\">").append(tag("name", variable.getKey()))
                        .append(tag("dataType", variable.getValue())).append("</stateVariable>");
            }
            return scpd.append("</serviceStateTable></scpd>").toString();
        }
    }
}
