package co.istad.notification.application.rest;

import co.istad.a8scommonsecurity.util.TenantSecurityUtils;
import co.istad.notification.application.dto.AlertChannelRequest;
import co.istad.notification.application.dto.AlertChannelResponse;
import co.istad.notification.service.AlertChannelService;
import co.istad.notification.service.dto.TelegramChat;
import co.istad.notification.service.dto.TelegramLink;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

/** Alert channels of the signed-in account. Nobody, admins included, can reach another account's channels here. */
@RestController
@RequestMapping("/api/v1/notifications/channels")
@RequiredArgsConstructor
public class AlertChannelController {

    private final AlertChannelService alertChannelService;

    @GetMapping
    public List<AlertChannelResponse> list(Authentication authentication) {
        return alertChannelService.list(ownerId(authentication)).stream().map(AlertChannelResponse::from).toList();
    }

    @PostMapping
    public ResponseEntity<AlertChannelResponse> create(@RequestBody AlertChannelRequest request, Authentication authentication) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(AlertChannelResponse.from(alertChannelService.create(ownerId(authentication), request.toInput())));
    }

    @PutMapping("/{id}")
    public AlertChannelResponse update(@PathVariable UUID id, @RequestBody AlertChannelRequest request, Authentication authentication) {
        return alertChannelService.update(ownerId(authentication), id, request.toInput())
                .map(AlertChannelResponse::from)
                .orElseThrow(this::notFound);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable UUID id, Authentication authentication) {
        alertChannelService.delete(ownerId(authentication), id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/test")
    public AlertChannelResponse sendTest(@PathVariable UUID id, Authentication authentication) {
        return alertChannelService.sendTest(ownerId(authentication), id)
                .map(AlertChannelResponse::from)
                .orElseThrow(this::notFound);
    }

    @PostMapping("/telegram-link")
    public TelegramLink createTelegramLink(Authentication authentication) {
        return alertChannelService.createTelegramLink(ownerId(authentication));
    }

    /** 204 while the caller has not pressed Start in the bot yet. */
    @GetMapping("/telegram-chat")
    public ResponseEntity<TelegramChat> findLinkedChat(Authentication authentication) {
        return alertChannelService.findLinkedChat(ownerId(authentication))
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    private UUID ownerId(Authentication authentication) {
        UUID ownerId = TenantSecurityUtils.resolveCallerUserId(authentication);
        if (ownerId == null) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "This login has no account.");
        }
        return ownerId;
    }

    private ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "This alert channel does not exist any more.");
    }
}
