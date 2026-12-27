package co.istad.cluster.application.rest;

import co.istad.cluster.service.dto.ClusterRemovalPlan;
import co.istad.cluster.service.exception.ClusterRemovalBlockedException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ClusterRemovalAdvice {

    public record RemovalBlocked(String message, ClusterRemovalPlan plan) {}

    @ExceptionHandler(ClusterRemovalBlockedException.class)
    public ResponseEntity<RemovalBlocked> removalBlocked(ClusterRemovalBlockedException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(new RemovalBlocked(ex.getMessage(), ex.getPlan()));
    }
}
