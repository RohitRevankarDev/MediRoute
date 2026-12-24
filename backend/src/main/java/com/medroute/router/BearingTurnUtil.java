package com.medroute.router;

import com.medroute.model.DispatchModels.TurnInstruction;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class BearingTurnUtil {
    private static final double EARTH_RADIUS_KM = 6371.0088;

    private BearingTurnUtil() {
    }

    public static double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        double latitudeDelta = Math.toRadians(lat2 - lat1);
        double longitudeDelta = Math.toRadians(lng2 - lng1);
        double firstLatitude = Math.toRadians(lat1);
        double secondLatitude = Math.toRadians(lat2);
        double haversine = Math.sin(latitudeDelta / 2.0) * Math.sin(latitudeDelta / 2.0)
                + Math.cos(firstLatitude) * Math.cos(secondLatitude)
                * Math.sin(longitudeDelta / 2.0) * Math.sin(longitudeDelta / 2.0);
        double boundedHaversine = Math.max(0.0, Math.min(1.0, haversine));
        return EARTH_RADIUS_KM * 2.0 * Math.atan2(
                Math.sqrt(boundedHaversine), Math.sqrt(1.0 - boundedHaversine));
    }

    public static double initialBearingDeg(double lat1, double lng1, double lat2, double lng2) {
        double firstLatitude = Math.toRadians(lat1);
        double secondLatitude = Math.toRadians(lat2);
        double longitudeDelta = Math.toRadians(lng2 - lng1);
        double y = Math.sin(longitudeDelta) * Math.cos(secondLatitude);
        double x = Math.cos(firstLatitude) * Math.sin(secondLatitude)
                - Math.sin(firstLatitude) * Math.cos(secondLatitude) * Math.cos(longitudeDelta);
        return (Math.toDegrees(Math.atan2(y, x)) + 360.0) % 360.0;
    }

    public static String classifyTurn(double incomingBearingDeg, double outgoingBearingDeg) {
        double delta = (outgoingBearingDeg - incomingBearingDeg) % 360.0;
        if (delta <= -180.0) {
            delta += 360.0;
        } else if (delta > 180.0) {
            delta -= 360.0;
        }
        double magnitude = Math.abs(delta);
        if (magnitude <= 20.0) {
            return "STRAIGHT";
        }
        if (delta > 20.0 && delta <= 55.0) {
            return "SLIGHT_RIGHT";
        }
        if (delta > 55.0 && delta <= 135.0) {
            return "RIGHT";
        }
        if (delta >= -55.0 && delta < -20.0) {
            return "SLIGHT_LEFT";
        }
        if (delta >= -135.0 && delta < -55.0) {
            return "LEFT";
        }
        return "U_TURN";
    }

    public static List<TurnInstruction> buildTurns(
            List<Integer> nodeIds,
            List<GraphRouterService.EdgeSnapshot> edges,
            Map<Integer, GraphRouterService.JunctionSnapshot> junctions) {
        if (nodeIds == null || edges == null || junctions == null || nodeIds.size() < 3) {
            return List.of();
        }
        List<TurnInstruction> instructions = new ArrayList<>();
        for (int index = 1; index < nodeIds.size() - 1; index++) {
            int previousId = nodeIds.get(index - 1);
            int junctionId = nodeIds.get(index);
            int nextId = nodeIds.get(index + 1);
            GraphRouterService.EdgeSnapshot incoming = findEdge(edges, previousId, junctionId);
            GraphRouterService.EdgeSnapshot outgoing = findEdge(edges, junctionId, nextId);
            GraphRouterService.JunctionSnapshot previous = junctions.get(previousId);
            GraphRouterService.JunctionSnapshot junction = junctions.get(junctionId);
            GraphRouterService.JunctionSnapshot next = junctions.get(nextId);
            if (incoming == null || outgoing == null || previous == null || junction == null || next == null) {
                continue;
            }
            String maneuver = classifyTurn(
                    initialBearingDeg(previous.lat(), previous.lng(), junction.lat(), junction.lng()),
                    initialBearingDeg(junction.lat(), junction.lng(), next.lat(), next.lng()));
            String direction = switch (maneuver) {
                case "STRAIGHT" -> "Continue";
                case "SLIGHT_RIGHT" -> "Bear slightly right";
                case "RIGHT" -> "Turn right";
                case "SLIGHT_LEFT" -> "Bear slightly left";
                case "LEFT" -> "Turn left";
                default -> "Make a U-turn";
            };
            String instructionText = direction + " at " + junction.name()
                    + " onto " + outgoing.name();
            instructions.add(new TurnInstruction(maneuver, junctionId, junction.name(),
                    incoming.distanceKm() * 1000.0, instructionText));
        }
        return List.copyOf(instructions);
    }

    private static GraphRouterService.EdgeSnapshot findEdge(
            List<GraphRouterService.EdgeSnapshot> edges, int fromId, int toId) {
        return edges.stream()
                .filter(edge -> edge.fromId() == fromId && edge.toId() == toId)
                .findFirst()
                .orElse(null);
    }
}
