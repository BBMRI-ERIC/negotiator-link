package eu.bbmri_eric.negotiator.negotiatorlink.core.reliability;

import static eu.bbmri_eric.negotiator.negotiatorlink.core.util.HashUtil.sha256Hex;
import static eu.bbmri_eric.negotiator.negotiatorlink.core.util.PayloadUtil.serialize;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.bbmri_eric.negotiator.negotiatorlink.adapter.HelpdeskClient;
import eu.bbmri_eric.negotiator.negotiatorlink.common.config.HelpdeskType;
import eu.bbmri_eric.negotiator.negotiatorlink.common.config.OrganizationConfig;
import eu.bbmri_eric.negotiator.negotiatorlink.common.model.Attachment;
import eu.bbmri_eric.negotiator.negotiatorlink.common.model.CommentType;
import eu.bbmri_eric.negotiator.negotiatorlink.common.model.CreateTicketRequest;
import eu.bbmri_eric.negotiator.negotiatorlink.common.model.HelpdeskAttachmentRef;
import eu.bbmri_eric.negotiator.negotiatorlink.common.model.IdempotencyKey;
import eu.bbmri_eric.negotiator.negotiatorlink.common.model.PostType;
import eu.bbmri_eric.negotiator.negotiatorlink.core.client.NegotiatorClient;
import eu.bbmri_eric.negotiator.negotiatorlink.core.config.OrganizationConfigRegistry;
import eu.bbmri_eric.negotiator.negotiatorlink.core.entity.OutboxIntent;
import eu.bbmri_eric.negotiator.negotiatorlink.core.entity.TicketMapping;
import eu.bbmri_eric.negotiator.negotiatorlink.core.entity.TicketMappingId;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.payload.AddCommentPayload;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.payload.AddNegotiationAttachmentPayload;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.payload.AddSystemCommentPayload;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.payload.CreatePostPayload;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.payload.CreateTicketPayload;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.payload.LinkTicketsPayload;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.payload.SendBulkResourceEventPayload;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.payload.SendResourceEventPayload;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.payload.SetStatePayload;
import eu.bbmri_eric.negotiator.negotiatorlink.core.repository.OriginatedPostRepository;
import eu.bbmri_eric.negotiator.negotiatorlink.core.repository.TicketMappingRepository;
import eu.bbmri_eric.negotiator.negotiatorlink.core.service.AttachmentForwardingService;
import eu.bbmri_eric.negotiator.negotiatorlink.core.service.AttachmentForwardingService.ResolvedAttachment;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;

/** The single place that maps an {@link OutboxIntentType} to a concrete client write call. */
@Slf4j
@Component
public class OutboxIntentDispatcher {

  private final OrganizationConfigRegistry registry;
  private final java.util.Map<HelpdeskType, HelpdeskClient> clients;
  private final NegotiatorClient negotiatorClient;
  private final TicketMappingRepository ticketMappingRepository;
  private final OriginatedPostRepository originatedPostRepository;
  private final AttachmentForwardingService attachmentForwardingService;
  private final PendingTicketCreationCache pendingTicketCreationCache;
  private final NegotiatorResourceTransitionErrorTranslator transitionErrorTranslator;
  private final ObjectMapper objectMapper;
  private final MeterRegistry meterRegistry;

  public OutboxIntentDispatcher(
      OrganizationConfigRegistry registry,
      java.util.Map<HelpdeskType, HelpdeskClient> clients,
      NegotiatorClient negotiatorClient,
      TicketMappingRepository ticketMappingRepository,
      OriginatedPostRepository originatedPostRepository,
      AttachmentForwardingService attachmentForwardingService,
      PendingTicketCreationCache pendingTicketCreationCache,
      NegotiatorResourceTransitionErrorTranslator transitionErrorTranslator,
      ObjectMapper objectMapper,
      MeterRegistry meterRegistry) {
    this.registry = registry;
    this.clients = clients;
    this.negotiatorClient = negotiatorClient;
    this.ticketMappingRepository = ticketMappingRepository;
    this.originatedPostRepository = originatedPostRepository;
    this.attachmentForwardingService = attachmentForwardingService;
    this.pendingTicketCreationCache = pendingTicketCreationCache;
    this.transitionErrorTranslator = transitionErrorTranslator;
    this.objectMapper = objectMapper;
    this.meterRegistry = meterRegistry;
  }

  public DispatchResult dispatch(OutboxIntent intent) {
    Timer.Sample sample = Timer.start(meterRegistry);
    try {
      return doDispatch(intent);
    } finally {
      sample.stop(
          Timer.builder("outbox_delivery_duration_seconds")
              .description("Latency of each outbound help-desk/Negotiator call, per intent type")
              .tag("intent_type", intent.getIntentType().name())
              .publishPercentileHistogram()
              .register(meterRegistry));
    }
  }

  private DispatchResult doDispatch(OutboxIntent intent) {
    OrganizationConfig config =
        registry
            .findByExternalId(intent.getOrganizationExtId())
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "Organization '"
                            + intent.getOrganizationExtId()
                            + "' no longer configured — cannot deliver intent "
                            + intent.getRowId()));
    HelpdeskClient client = clients.get(config.type());

    return switch (intent.getIntentType()) {
      case CREATE_TICKET -> createTicket(intent, config, client);
      case LINK_TICKETS -> linkTickets(intent, config, client);
      case ADD_COMMENT -> addComment(intent, config, client);
      case ADD_SYSTEM_COMMENT -> addSystemComment(intent, config, client);
      case SET_NEGOTIATION_STATE -> {
        client.updateNegotiationState(intent.getTargetId(), readState(intent).value(), config);
        yield DispatchResult.empty();
      }
      case SET_RESOURCE_STATE -> {
        client.updateResourceState(intent.getTargetId(), readState(intent).value(), config);
        yield DispatchResult.empty();
      }
      case SET_TICKET_STATE -> {
        client.updateTicketState(intent.getTargetId(), readState(intent).value(), config);
        yield DispatchResult.empty();
      }
      case CREATE_POST -> createPost(intent, config, client);
      case SEND_RESOURCE_EVENT -> sendResourceEvent(intent, config);
      case SEND_BULK_RESOURCE_EVENT -> sendBulkResourceEvent(intent, config);
    };
  }

  private DispatchResult createTicket(
      OutboxIntent intent, OrganizationConfig config, HelpdeskClient client) {
    CreateTicketPayload payload = read(intent, CreateTicketPayload.class);

    List<ResolvedAttachment> resolved =
        attachmentForwardingService.getNegotiationPayloadAttachmentsToForward(
            payload.negotiationId(), payload.attachmentIds(), config, Set.of());
    List<Attachment> attachments = resolved.stream().map(ResolvedAttachment::attachment).toList();

    CreateTicketRequest request =
        new CreateTicketRequest(
            payload.title(),
            payload.negotiationState(),
            payload.resourceState(),
            payload.ticketBody(),
            attachments);
    String ticketId =
        client.createTicket(request, config, IdempotencyKey.fromOutboxRowId(intent.getRowId()));
    log.info(
        "Created ticket '{}' for negotiation '{}' org '{}'",
        ticketId,
        payload.negotiationId(),
        intent.getOrganizationExtId());

    List<TicketMapping> ticketMappings = new ArrayList<>();
    for (CreateTicketPayload.ResourceMappingRef ref : payload.resources()) {
      ticketMappings.add(
          new TicketMapping(
              new TicketMappingId(payload.negotiationId(), ticketId, ref.resourceId()),
              ref.resourceSourceId(),
              ref.resourceOrgId(),
              intent.getOrganizationExtId()));
    }

    List<PendingIntent> initialComments = new ArrayList<>();
    for (String postText : payload.postTexts()) {
      initialComments.add(
          new PendingIntent(
              OutboxIntentType.ADD_COMMENT,
              TargetKind.TICKET,
              ticketId,
              payload.negotiationId(),
              intent.getOrganizationExtId(),
              serialize(new AddCommentPayload(postText, CommentType.PLAIN_TEXT))));
    }

    DispatchResult.ForwardedAttachmentsRecord forwarded =
        new DispatchResult.ForwardedAttachmentsRecord(
            payload.negotiationId(),
            intent.getOrganizationExtId(),
            ticketId,
            resolved.stream().map(ResolvedAttachment::attachmentId).toList());
    return new DispatchResult(ticketMappings, Optional.of(forwarded), initialComments);
  }

  private DispatchResult linkTickets(
      OutboxIntent intent, OrganizationConfig config, HelpdeskClient client) {
    LinkTicketsPayload payload = read(intent, LinkTicketsPayload.class);
    List<String> ticketIds = new ArrayList<>();
    for (String resourceSourceId : payload.resourceSourceIds()) {
      ticketMappingRepository
          .findByIdNegotiationIdAndResourceSourceId(payload.negotiationId(), resourceSourceId)
          .ifPresent(mapping -> ticketIds.add(mapping.getId().getHelpdeskTicketId()));
    }
    if (pendingTicketCreationCache.isTracked(payload.negotiationId())) {
      throw new PendingTicketCreationException(payload.negotiationId());
    }
    if (ticketIds.size() > 1) {
      client.linkRelatedTickets(ticketIds, config);
    }
    return DispatchResult.empty();
  }

  private DispatchResult addComment(
      OutboxIntent intent, OrganizationConfig config, HelpdeskClient client) {
    JsonNode node = readTree(intent);
    if (node.hasNonNull("negotiationAttachmentIds")) {
      return addCommentWithNewAttachments(node, intent, config, client);
    }

    AddCommentPayload payload = convert(node, AddCommentPayload.class);
    client.addComment(
        intent.getTargetId(),
        payload.text(),
        payload.commentType(),
        config,
        IdempotencyKey.fromOutboxRowId(intent.getRowId()));
    return DispatchResult.empty();
  }

  private DispatchResult addSystemComment(
      OutboxIntent intent, OrganizationConfig config, HelpdeskClient client) {
    AddSystemCommentPayload payload = read(intent, AddSystemCommentPayload.class);
    client.addSystemComment(
        intent.getTargetId(),
        payload.message(),
        config,
        IdempotencyKey.fromOutboxRowId(intent.getRowId()));
    return DispatchResult.empty();
  }

  private DispatchResult createPost(
      OutboxIntent intent, OrganizationConfig config, HelpdeskClient client) {
    CreatePostPayload payload = read(intent, CreatePostPayload.class);
    String organizationExtId = config.organizationExternalId();

    String textHash = sha256Hex(payload.signedText());
    boolean alreadyConsumed =
        originatedPostRepository
            .findFirstByTextHashAndOrganizationExtIdAndTicketIdOrderByCreatedAtAsc(
                textHash, organizationExtId, payload.ticketId())
            .isEmpty();
    if (alreadyConsumed) {
      log.info(
          "originated_post for negotiation '{}' already consumed by echo — post already created, skipping",
          payload.negotiationId());
      return DispatchResult.empty();
    }
    negotiatorClient.createPost(
        payload.negotiationId(),
        payload.signedText(),
        organizationExtId,
        payload.postType(),
        config);
    log.info(
        "Forwarded help desk post to negotiation '{}' as {} post",
        payload.negotiationId(),
        payload.postType());

    forwardPostAttachments(payload, config, client);
    return DispatchResult.empty();
  }

  /**
   * Downloads each helpdesk post attachment and re-uploads it to the negotiation, matching the
   * post's visibility: PRIVATE posts forward org-scoped (PRIVATE) attachments, PUBLIC posts forward
   * unscoped (PUBLIC) attachments.
   *
   * <p>TODO:Currently, there is no endpoint in Negotiator to do it in one call along with the post
   * creation. Rewrite it once such an endpoint is available.
   */
  private void forwardPostAttachments(
      CreatePostPayload payload, OrganizationConfig config, HelpdeskClient client) {
    if (payload.attachments() == null || payload.attachments().isEmpty()) {
      return;
    }
    String attachmentOrgScope =
        payload.postType() == PostType.PRIVATE ? config.organizationExternalId() : null;
    for (HelpdeskAttachmentRef ref : payload.attachments()) {
      byte[] content = client.downloadAttachment(ref.downloadPath(), config);
      negotiatorClient.uploadAttachment(
          payload.negotiationId(),
          new Attachment(ref.filename(), ref.contentType(), content),
          attachmentOrgScope,
          config);
      log.info(
          "Forwarded help desk attachment '{}' to negotiation '{}'",
          ref.filename(),
          payload.negotiationId());
    }
  }

  private DispatchResult sendResourceEvent(OutboxIntent intent, OrganizationConfig config) {
    SendResourceEventPayload payload = read(intent, SendResourceEventPayload.class);
    try {
      negotiatorClient.sendResourceEvent(
          payload.negotiationId(), payload.resourceSourceId(), payload.event(), config);
      return DispatchResult.empty();
    } catch (RestClientResponseException e) {
      return handleTransitionRejection(
          e,
          intent,
          () ->
              findTicketIdForSingleResourceTransition(
                  payload.negotiationId(), payload.resourceSourceId()));
    }
  }

  private DispatchResult sendBulkResourceEvent(OutboxIntent intent, OrganizationConfig config) {
    SendBulkResourceEventPayload payload = read(intent, SendBulkResourceEventPayload.class);
    try {
      negotiatorClient.sendBulkResourceEvent(
          payload.negotiationId(), payload.resourceIds(), payload.targetState(), config);
      return DispatchResult.empty();
    } catch (RestClientResponseException e) {
      return handleTransitionRejection(
          e,
          intent,
          () ->
              findTicketIdForBulkResourceTransition(
                  payload.negotiationId(), payload.resourceIds()));
    }
  }

  /**
   * Turns a recognized Negotiator transition rejection into an {@code ADD_SYSTEM_COMMENT} follow-up
   * for the originating ticket, so the help desk user knows why the transition did not succeed. The
   * send intent itself is then treated as delivered: Negotiator received it and definitively
   * rejected it, so retrying is pointless. An unrecognized error is re-thrown so the normal failure
   * path applies.
   */
  private DispatchResult handleTransitionRejection(
      RestClientResponseException error, OutboxIntent intent, Supplier<String> ticketIdResolver) {
    Optional<String> comment = transitionErrorTranslator.translate(error);
    if (comment.isEmpty()) {
      throw error;
    }
    String ticketId = ticketIdResolver.get();
    log.info(
        "Negotiator rejected transition for intent {} ({}) — reporting to ticket {}",
        intent.getRowId(),
        intent.getIntentType(),
        ticketId);
    PendingIntent commentIntent =
        new PendingIntent(
            OutboxIntentType.ADD_SYSTEM_COMMENT,
            TargetKind.TICKET,
            ticketId,
            intent.getNegotiationId(),
            intent.getOrganizationExtId(),
            serialize(new AddSystemCommentPayload(comment.get())));
    return new DispatchResult(List.of(), Optional.empty(), List.of(commentIntent));
  }

  private String findTicketIdForSingleResourceTransition(
      String negotiationId, String resourceSourceId) {
    return ticketMappingRepository
        .findByIdNegotiationIdAndResourceSourceId(negotiationId, resourceSourceId)
        .orElseThrow()
        .getId()
        .getHelpdeskTicketId();
  }

  /**
   * Resolves the single ticket ID behind a bulk transition. All of {@code resourceIds} map to the
   * same ticket, so the first mapping for the negotiation whose {@code resourceId} is one of them
   * identifies it.
   */
  private String findTicketIdForBulkResourceTransition(
      String negotiationId, List<Long> resourceIds) {
    Set<String> wanted = resourceIds.stream().map(String::valueOf).collect(Collectors.toSet());
    return ticketMappingRepository.findByIdNegotiationId(negotiationId).stream()
        .filter(m -> wanted.contains(m.getId().getResourceId()))
        .findFirst()
        .orElseThrow()
        .getId()
        .getHelpdeskTicketId();
  }

  private DispatchResult addCommentWithNewAttachments(
      JsonNode node, OutboxIntent intent, OrganizationConfig config, HelpdeskClient client) {
    AddNegotiationAttachmentPayload payload = convert(node, AddNegotiationAttachmentPayload.class);
    Set<String> alreadyForwarded =
        attachmentForwardingService.alreadyForwardedIds(
            intent.getOrganizationExtId(), intent.getTargetId());
    List<ResolvedAttachment> resolved =
        attachmentForwardingService.getNegotiationPayloadAttachmentsToForward(
            payload.negotiationId(), payload.negotiationAttachmentIds(), config, alreadyForwarded);
    client.addComment(
        intent.getTargetId(),
        payload.text(),
        CommentType.PLAIN_TEXT,
        resolved.stream().map(ResolvedAttachment::attachment).toList(),
        config,
        IdempotencyKey.fromOutboxRowId(intent.getRowId()));
    DispatchResult.ForwardedAttachmentsRecord forwarded =
        new DispatchResult.ForwardedAttachmentsRecord(
            payload.negotiationId(),
            intent.getOrganizationExtId(),
            intent.getTargetId(),
            resolved.stream().map(ResolvedAttachment::attachmentId).toList());
    return new DispatchResult(List.of(), Optional.of(forwarded));
  }

  private SetStatePayload readState(OutboxIntent intent) {
    return read(intent, SetStatePayload.class);
  }

  private <T> T read(OutboxIntent intent, Class<T> type) {
    try {
      return objectMapper.readValue(intent.getPayload(), type);
    } catch (IOException e) {
      throw new IllegalStateException("Unreadable payload for intent " + intent.getRowId(), e);
    }
  }

  private JsonNode readTree(OutboxIntent intent) {
    try {
      return objectMapper.readTree(intent.getPayload());
    } catch (IOException e) {
      throw new IllegalStateException("Unreadable payload for intent " + intent.getRowId(), e);
    }
  }

  private <T> T convert(JsonNode node, Class<T> type) {
    return objectMapper.convertValue(node, type);
  }
}
