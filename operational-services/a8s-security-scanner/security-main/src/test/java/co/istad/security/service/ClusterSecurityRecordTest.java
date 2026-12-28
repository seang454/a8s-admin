package co.istad.security.service;

import co.istad.security.service.port.output.SecurityPostureRepositoryPort;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ClusterSecurityRecordTest {

    private final SecurityPostureRepositoryPort repository = mock(SecurityPostureRepositoryPort.class);
    private final SecurityPostureApplicationServiceImpl service = service();

    private SecurityPostureApplicationServiceImpl service() {
        var service = mock(SecurityPostureApplicationServiceImpl.class, CALLS_REAL_METHODS);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "repositoryPort", repository);
        return service;
    }

    @ParameterizedTest
    @CsvSource({"ACTIVE,true", "INSTALLED_HIDDEN,true", "FAILED,true", "FAILED,false", "DECLINED,false", "NOT_INSTALLED,false"})
    void oldRowsCanBeDeleted(String status, boolean clusterGone) {
        when(repository.findClusterSecurityAddonByClusterId("c")).thenReturn(Optional.of(Map.of("status", status)));
        service.deleteClusterSecurityRecord("c", clusterGone);
        verify(repository).deleteClusterSecurityAddon("c");
    }

    @ParameterizedTest
    @CsvSource({"ACTIVE", "INSTALLED_HIDDEN", "INSTALLING", "UNINSTALLING"})
    void aClusterThatMayStillHaveTheToolsIsNotForgotten(String status) {
        when(repository.findClusterSecurityAddonByClusterId("c")).thenReturn(Optional.of(Map.of("status", status)));
        assertThatThrownBy(() -> service.deleteClusterSecurityRecord("c", false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Uninstall them first");
        verify(repository, never()).deleteClusterSecurityAddon(any());
    }

    @Test
    void anUnknownRowIsReported() {
        when(repository.findClusterSecurityAddonByClusterId("c")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.deleteClusterSecurityRecord("c", true)).isInstanceOf(NoSuchElementException.class);
    }
}
