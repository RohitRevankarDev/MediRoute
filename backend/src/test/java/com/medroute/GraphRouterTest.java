package com.medroute;

import com.medroute.model.Enums;
import com.medroute.router.BearingTurnUtil;
import com.medroute.router.GraphRouterService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GraphRouterTest {
    @Test
    void dijkstraAndAstarReturnSameOptimalRouteAndAstarExploresNoMoreNodes() {
        GraphRouterService router = router(optimalGraph());

        var dijkstra = router.findRoute(1, 4, Enums.EngineMode.DIJKSTRA);
        var astar = router.findRoute(1, 4, Enums.EngineMode.ASTAR);

        assertTrue(dijkstra.reachable());
        assertTrue(astar.reachable());
        assertEquals(dijkstra.etaMins(), astar.etaMins(), 1.0e-9);
        assertEquals(dijkstra.distanceKm(), astar.distanceKm(), 1.0e-9);
        assertTrue(astar.nodesExplored() <= dijkstra.nodesExplored());
    }

    @Test
    void respectsOneWayEdgesBypassesBlockedRoadsAndHandlesUnreachableAndSameNode() {
        GraphRouterService router = router(blockedAndOneWayGraph());

        var oneWayReverse = router.findRoute(2, 1, Enums.EngineMode.DIJKSTRA);
        var bypass = router.findRoute(1, 3, Enums.EngineMode.DIJKSTRA);
        var unreachable = router.findRoute(1, 5, Enums.EngineMode.ASTAR);
        var sameNode = router.findRoute(1, 1, Enums.EngineMode.DIJKSTRA);

        assertFalse(oneWayReverse.reachable());
        assertTrue(bypass.reachable());
        assertTrue(bypass.nodeIds().contains(4));
        assertFalse(bypass.edgeIds().contains(2));
        assertFalse(unreachable.reachable());
        assertTrue(sameNode.reachable());
        assertEquals(List.of(1), sameNode.nodeIds());
        assertEquals(0.0, sameNode.etaMins(), 0.0);
    }

    @Test
    void herdPenaltyMovesTheSecondRouteToTheParallelPath() {
        GraphRouterService router = router(optimalGraph());
        var firstRoute = router.findRoute(1, 4, Enums.EngineMode.DIJKSTRA);
        assertEquals(List.of(1, 2, 4), firstRoute.nodeIds());

        router.registerActiveEdges(firstRoute.edgeIds());
        var secondRoute = router.findRoute(1, 4, Enums.EngineMode.DIJKSTRA);

        assertEquals(List.of(1, 3, 4), secondRoute.nodeIds());
    }

    @Test
    void classifiesAllSupportedTurnManeuvers() {
        assertEquals("STRAIGHT", BearingTurnUtil.classifyTurn(0.0, 10.0));
        assertEquals("SLIGHT_RIGHT", BearingTurnUtil.classifyTurn(0.0, 35.0));
        assertEquals("RIGHT", BearingTurnUtil.classifyTurn(0.0, 90.0));
        assertEquals("SLIGHT_LEFT", BearingTurnUtil.classifyTurn(0.0, -35.0));
        assertEquals("LEFT", BearingTurnUtil.classifyTurn(0.0, -90.0));
        assertEquals("U_TURN", BearingTurnUtil.classifyTurn(0.0, 180.0));
    }

    private static GraphRouterService router(GraphRouterService.GraphSnapshot graph) {
        return GraphRouterService.withGraphSnapshot(graph);
    }

    private static GraphRouterService.GraphSnapshot optimalGraph() {
        List<GraphRouterService.JunctionSnapshot> junctions = List.of(
                junction(1, 0.0, 0.0),
                junction(2, 0.0, 0.01),
                junction(3, 0.01, 0.01),
                junction(4, 0.0, 0.02));
        List<GraphRouterService.EdgeSnapshot> edges = List.of(
                edge(1, 1, 2, 1.111, 2.0, false),
                edge(2, 2, 4, 1.111, 2.0, false),
                edge(3, 1, 3, 1.572, 2.2, false),
                edge(4, 3, 4, 1.572, 2.2, false));
        return snapshot(junctions, edges);
    }

    private static GraphRouterService.GraphSnapshot blockedAndOneWayGraph() {
        List<GraphRouterService.JunctionSnapshot> junctions = List.of(
                junction(1, 0.0, 0.0),
                junction(2, 0.0, 0.01),
                junction(3, 0.0, 0.02),
                junction(4, 0.01, 0.01),
                junction(5, 0.03, 0.03));
        List<GraphRouterService.EdgeSnapshot> edges = List.of(
                edge(1, 1, 2, 1.0, 1.0, false),
                edge(2, 2, 3, 1.0, 1.0, true),
                edge(3, 1, 4, 1.5, 2.0, false),
                edge(4, 4, 3, 1.5, 2.0, false));
        return snapshot(junctions, edges);
    }

    private static GraphRouterService.GraphSnapshot snapshot(
            List<GraphRouterService.JunctionSnapshot> junctions,
            List<GraphRouterService.EdgeSnapshot> edges) {
        Map<Integer, GraphRouterService.JunctionSnapshot> junctionMap = new HashMap<>();
        junctions.forEach(junction -> junctionMap.put(junction.id(), junction));
        Map<Integer, GraphRouterService.EdgeSnapshot> edgeMap = new HashMap<>();
        Map<Integer, List<GraphRouterService.EdgeSnapshot>> outgoing = new HashMap<>();
        double maxSpeed = 0.0;
        for (GraphRouterService.EdgeSnapshot edge : edges) {
            edgeMap.put(edge.id(), edge);
            outgoing.computeIfAbsent(edge.fromId(), ignored -> new ArrayList<>()).add(edge);
            maxSpeed = Math.max(maxSpeed, edge.distanceKm() / edge.baseMins());
        }
        Map<Integer, List<GraphRouterService.EdgeSnapshot>> immutableOutgoing = new HashMap<>();
        outgoing.forEach((node, adjacent) -> immutableOutgoing.put(node, List.copyOf(adjacent)));
        return new GraphRouterService.GraphSnapshot(junctionMap, edgeMap, immutableOutgoing, maxSpeed);
    }

    private static GraphRouterService.JunctionSnapshot junction(int id, double lat, double lng) {
        return new GraphRouterService.JunctionSnapshot(id, "Junction " + id, "Test", lat, lng);
    }

    private static GraphRouterService.EdgeSnapshot edge(
            int id, int fromId, int toId, double distanceKm, double baseMins, boolean blocked) {
        GraphRouterService.JunctionSnapshot from = new GraphRouterService.JunctionSnapshot(
                fromId, "Junction " + fromId, "Test", 0.0, (fromId - 1) * 0.01);
        GraphRouterService.JunctionSnapshot to = new GraphRouterService.JunctionSnapshot(
                toId, "Junction " + toId, "Test", 0.0, (toId - 1) * 0.01);
        List<List<Double>> geometry = List.of(
                List.of(from.lng(), from.lat()), List.of(to.lng(), to.lat()));
        return new GraphRouterService.EdgeSnapshot(id, fromId, toId, "Test Road",
                "PRIMARY", distanceKm, baseMins, 1.0, blocked, geometry);
    }
}
