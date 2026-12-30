package co.istad.dbaas.application.service;

import co.istad.dbaas.service.port.input.GitOpsDbClusterUseCase.Placement;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.*;

class DatabaseDiskServiceTest {

    private final DatabasePodClient cluster = mock(DatabasePodClient.class);
    private final DatabaseDiskService disks = new DatabaseDiskService(cluster);
    private final Placement place = new Placement("cluster-1", "ws", "shop", "MONGODB");

    DatabaseDiskServiceTest() {
        disks.pauseMillis = 1;
    }

    @Test
    void triesAgainWhileTheClusterIsAway() {
        doReturn(null, null, List.of("d")).when(cluster).disks(true, "cluster-1", "ws", "shop", "MONGODB", "t");
        assertTrue(disks.delete(Map.of("placement", place), "t"));
        verify(cluster, times(3)).disks(true, "cluster-1", "ws", "shop", "MONGODB", "t");
    }

    @Test
    void saysWhenTheDisksAreStillThere() {
        when(cluster.disks(anyBoolean(), any(), any(), any(), any(), any())).thenReturn(null);
        assertFalse(disks.delete(Map.of("placement", place), "t"));
        assertTrue(disks.delete(Map.of("gitopsDeleted", false), "t"));
    }

    @Test
    void onlyDisksThatAreReallyThereStopANewDatabase() {
        when(cluster.disks(false, "cluster-1", "ws", "shop", "MONGODB", "t")).thenReturn(null).thenReturn(List.of());
        assertTrue(disks.findObstacle(place, "t").isEmpty());
        assertTrue(disks.findObstacle(place, "t").isEmpty());
        doReturn(List.of("d")).when(cluster).disks(false, "cluster-1", "ws", "shop", "MONGODB", "t");
        assertEquals(DatabaseDiskService.LEFT_OVER, disks.findObstacle(place, "t").orElseThrow());
    }
}
