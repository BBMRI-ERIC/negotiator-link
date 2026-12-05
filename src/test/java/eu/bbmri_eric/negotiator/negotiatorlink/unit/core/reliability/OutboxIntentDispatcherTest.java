package eu.bbmri_eric.negotiator.negotiatorlink.unit.core.reliability;

import static eu.bbmri_eric.negotiator.negotiatorlink.util.TestUtil.organizationConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.bbmri_eric.negotiator.negotiatorlink.adapter.HelpdeskClient;
import eu.bbmri_eric.negotiator.negotiatorlink.common.config.HelpdeskType;
import eu.bbmri_eric.negotiator.negotiatorlink.common.config.OrganizationConfig;
import eu.bbmri_eric.negotiator.negotiatorlink.common.config.TicketStrategy;
import eu.bbmri_eric.negotiator.negotiatorlink.common.model.Attachment;
import eu.bbmri_eric.negotiator.negotiatorlink.common.model.CommentType;
import eu.bbmri_eric.negotiator.negotiatorlink.common.model.HelpdeskAttachmentRef;
import eu.bbmri_eric.negotiator.negotiatorlink.common.model.IdempotencyKey;
import eu.bbmri_eric.negotiator.negotiatorlink.common.model.PostType;
import eu.bbmri_eric.negotiator.negotiatorlink.core.client.NegotiatorClient;
import eu.bbmri_eric.negotiator.negotiatorlink.core.config.OrganizationConfigRegistry;
import eu.bbmri_eric.negotiator.negotiatorlink.core.entity.OriginatedPost;
import eu.bbmri_eric.negotiator.negotiatorlink.core.entity.OutboxIntent;
import eu.bbmri_eric.negotiator.negotiatorlink.core.entity.TicketMapping;
import eu.bbmri_eric.negotiator.negotiatorlink.core.entity.TicketMappingId;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.DispatchResult;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.NegotiatorResourceTransitionErrorTranslator;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.OutboxIntentDispatcher;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.OutboxIntentType;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.PendingIntent;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.PendingTicketCreationCache;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.PendingTicketCreationException;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.TargetKind;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.payload.AddCommentPayload;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.payload.AddSystemCommentPayload;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.payload.CreatePostPayload;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.payload.CreateTicketPayload;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.payload.CreateTicketPayload.ResourceMappingRef;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.payload.LinkTicketsPayload;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.payload.SendBulkResourceEventPayload;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.payload.SendResourceEventPayload;
import eu.bbmri_eric.negotiator.negotiatorlink.core.reliability.payload.SetStatePayload;
import eu.bbmri_eric.negotiator.negotiatorlink.core.repository.OriginatedPostRepository;
import eu.bbmri_eric.negotiator.negotiatorlink.core.repository.TicketMappingRepository;
import eu.bbmri_eric.negotiator.negotiatorlink.core.service.AttachmentForwardingService;
import eu.bbmri_eric.negotiator.negotiatorlink.core.util.HashUtil;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;

@ExtendWith(MockitoExtension.class)
class OutboxIntentDispatcherTest {

  private static final String NEGOTIATION_ID = "neg-1";
  private static final String TICKET_ID = "ticket-7";
  private static final long ROW_ID = 1234L;
  private static final String ORG_EXT_ID = "bbmri:DE:MHH";
  private static final String ORG_ID = "42";
  private static final String RESOURCE_SOURCE_ID = "biobank:DE:MHH:collection1";
  private static final String EVENT = "MARK_AS_CHECKING_AVAILABILITY";
  private static final String SIGNED_TEXT = "From: Jane <jane@mhh.de>\n\nHello";

  @Mock private OrganizationConfigRegistry registry;
  @Mock private HelpdeskClient helpdeskClient;
  @Mock private NegotiatorClient negotiatorClient;
  @Mock private TicketMappingRepository ticketMappingRepository;
  @Mock private OriginatedPostRepository originatedPostRepository;
  @Mock private AttachmentForwardingService attachmentForwardingService;
  @Mock private PendingTicketCreationCache pendingTicketCreationCache;
  @Mock private NegotiatorResourceTransitionErrorTranslator transitionErrorTranslator;

  private final ObjectMapper objectMapper = new ObjectMapper();
  private OrganizationConfig config;
  private OutboxIntentDispatcher dispatcher;
  private SimpleMeterRegistry meterRegistry;

  @BeforeEach
  void setUp() {
    config = organizationConfig(ORG_EXT_ID, TicketStrategy.PER_RESOURCE);
    meterRegistry = new SimpleMeterRegistry();
    dispatcher =
        new OutboxIntentDispatcher(
            registry,
            Map.of(HelpdeskType.ZAMMAD, helpdeskClient),
            negotiatorClient,
            ticketMappingRepository,
            originatedPostRepository,
            attachmentForwardingService,
            pendingTicketCreationCache,
            transitionErrorTranslator,
            objectMapper,
            meterRegistry);
    when(registry.findByExternalId(ORG_EXT_ID)).thenReturn(Optional.of(config));
  }

  @Test
  void dispatch_recordsDeliveryDurationTimerTaggedByIntentType() {
    dispatcher.dispatch(
        intent(
            OutboxIntentType.SEND_RESOURCE_EVENT,
            new SendResourceEventPayload(NEGOTIATION_ID, RESOURCE_SOURCE_ID, EVENT)));

    var timer =
        meterRegistry
            .find("outbox_delivery_duration_seconds")
            .tag("intent_type", "SEND_RESOURCE_EVENT")
            .timer();
    assertTrue(timer != null && timer.count() == 1L);
  }

  @Test
  void dispatch_sendResourceEvent_callsNegotiator() {
    dispatcher.dispatch(
        intent(
            OutboxIntentType.SEND_RESOURCE_EVENT,
            new SendResourceEventPayload(NEGOTIATION_ID, RESOURCE_SOURCE_ID, EVENT)));

    verify(negotiatorClient)
        .sendResourceEvent(eq(NEGOTIATION_ID), eq(RESOURCE_SOURCE_ID), eq(EVENT), eq(config));
  }

  @Test
  void dispatch_sendResourceEvent_failure_propagatesToDeliverer() {
    doThrow(HttpClientErrorException.create(HttpStatus.BAD_REQUEST, "bad", null, null, null))
        .when(negotiatorClient)
        .sendResourceEvent(any(), any(), any(), any());
    assertThrows(
        HttpClientErrorException.class,
        () ->
            dispatcher.dispatch(
                intent(
                    OutboxIntentType.SEND_RESOURCE_EVENT,
                    new SendResourceEventPayload(NEGOTIATION_ID, RESOURCE_SOURCE_ID, EVENT))));
  }

  @Test
  void dispatch_sendBulkResourceEvent_callsNegotiator() {
    dispatcher.dispatch(
        intent(
            OutboxIntentType.SEND_BULK_RESOURCE_EVENT,
            new SendBulkResourceEventPayload(NEGOTIATION_ID, List.of(101L, 102L), "CHECKING")));

    verify(negotiatorClient)
        .sendBulkResourceEvent(
            eq(NEGOTIATION_ID), eq(List.of(101L, 102L)), eq("CHECKING"), eq(config));
  }

  @Test
  void dispatch_sendResourceEvent_recognizedRejection_returnsSystemCommentForTicket() {
    HttpClientErrorException rejection =
        HttpClientErrorException.create(HttpStatus.CONFLICT, "conflict", null, null, null);
    doThrow(rejection)
        .when(negotiatorClient)
        .sendResourceEvent(eq(NEGOTIATION_ID), eq(RESOURCE_SOURCE_ID), eq(EVENT), eq(config));
    when(transitionErrorTranslator.translate(rejection))
        .thenReturn(Optional.of("Mark as Available cannot fire while Paused."));
    when(ticketMappingRepository.findByIdNegotiationIdAndResourceSourceId(
            NEGOTIATION_ID, RESOURCE_SOURCE_ID))
        .thenReturn(Optional.of(ticketMapping()));

    DispatchResult result =
        dispatcher.dispatch(
            intent(
                OutboxIntentType.SEND_RESOURCE_EVENT,
                new SendResourceEventPayload(NEGOTIATION_ID, RESOURCE_SOURCE_ID, EVENT)));

    assertEquals(1, result.followUpIntents().size());
    PendingIntent comment = result.followUpIntents().getFirst();
    assertEquals(OutboxIntentType.ADD_SYSTEM_COMMENT, comment.outboxIntentType());
    assertEquals(TargetKind.TICKET, comment.targetKind());
    assertEquals(TICKET_ID, comment.targetId());
    assertTrue(comment.payloadJson().contains("Mark as Available cannot fire while Paused."));
  }

  @Test
  void dispatch_sendBulkResourceEvent_recognizedRejection_returnsSystemCommentForTicket() {
    HttpClientErrorException rejection =
        HttpClientErrorException.create(HttpStatus.CONFLICT, "conflict", null, null, null);
    doThrow(rejection).when(negotiatorClient).sendBulkResourceEvent(any(), any(), any(), any());
    when(transitionErrorTranslator.translate(rejection))
        .thenReturn(Optional.of("Information Requirement not met."));
    when(ticketMappingRepository.findByIdNegotiationId(NEGOTIATION_ID))
        .thenReturn(
            List.of(
                mapping("other-ticket", "900"),
                mapping(TICKET_ID, "101"),
                mapping(TICKET_ID, "102")));

    DispatchResult result =
        dispatcher.dispatch(
            intent(
                OutboxIntentType.SEND_BULK_RESOURCE_EVENT,
                new SendBulkResourceEventPayload(NEGOTIATION_ID, List.of(101L, 102L), "CHECKING")));

    assertEquals(1, result.followUpIntents().size());
    PendingIntent comment = result.followUpIntents().getFirst();
    assertEquals(OutboxIntentType.ADD_SYSTEM_COMMENT, comment.outboxIntentType());
    assertEquals(TargetKind.TICKET, comment.targetKind());
    assertEquals(TICKET_ID, comment.targetId());
    assertTrue(comment.payloadJson().contains("Information Requirement not met."));
  }

  @Test
  void dispatch_sendResourceEvent_unrecognizedRejection_propagates() {
    HttpClientErrorException rejection =
        HttpClientErrorException.create(HttpStatus.CONFLICT, "conflict", null, null, null);
    doThrow(rejection).when(negotiatorClient).sendResourceEvent(any(), any(), any(), any());
    when(transitionErrorTranslator.translate(rejection)).thenReturn(Optional.empty());

    assertThrows(
        HttpClientErrorException.class,
        () ->
            dispatcher.dispatch(
                intent(
                    OutboxIntentType.SEND_RESOURCE_EVENT,
                    new SendResourceEventPayload(NEGOTIATION_ID, RESOURCE_SOURCE_ID, EVENT))));
    verify(ticketMappingRepository, never()).findByIdNegotiationIdAndResourceSourceId(any(), any());
  }

  @Test
  void dispatch_createPost_originatedPostPresent_createsPrivatePost() {
    when(originatedPostRepository
            .findFirstByTextHashAndOrganizationExtIdAndTicketIdOrderByCreatedAtAsc(
                HashUtil.sha256Hex(SIGNED_TEXT), ORG_EXT_ID, TICKET_ID))
        .thenReturn(
            Optional.of(
                new OriginatedPost(HashUtil.sha256Hex(SIGNED_TEXT), ORG_EXT_ID, TICKET_ID)));

    dispatcher.dispatch(
        intent(
            OutboxIntentType.CREATE_POST,
            new CreatePostPayload(
                NEGOTIATION_ID, TICKET_ID, SIGNED_TEXT, List.of(), PostType.PRIVATE)));

    verify(negotiatorClient)
        .createPost(
            eq(NEGOTIATION_ID), eq(SIGNED_TEXT), eq(ORG_EXT_ID), eq(PostType.PRIVATE), eq(config));
  }

  @Test
  void dispatch_createPost_publicType_createsPublicPost() {
    when(originatedPostRepository
            .findFirstByTextHashAndOrganizationExtIdAndTicketIdOrderByCreatedAtAsc(
                HashUtil.sha256Hex(SIGNED_TEXT), ORG_EXT_ID, TICKET_ID))
        .thenReturn(
            Optional.of(
                new OriginatedPost(HashUtil.sha256Hex(SIGNED_TEXT), ORG_EXT_ID, TICKET_ID)));

    dispatcher.dispatch(
        intent(
            OutboxIntentType.CREATE_POST,
            new CreatePostPayload(
                NEGOTIATION_ID, TICKET_ID, SIGNED_TEXT, List.of(), PostType.PUBLIC)));

    verify(negotiatorClient)
        .createPost(
            eq(NEGOTIATION_ID), eq(SIGNED_TEXT), eq(ORG_EXT_ID), eq(PostType.PUBLIC), eq(config));
  }

  @Test
  void dispatch_createPost_originatedPostConsumedByEcho_skipsCreate() {
    when(originatedPostRepository
            .findFirstByTextHashAndOrganizationExtIdAndTicketIdOrderByCreatedAtAsc(
                HashUtil.sha256Hex(SIGNED_TEXT), ORG_EXT_ID, TICKET_ID))
        .thenReturn(Optional.empty());

    dispatcher.dispatch(
        intent(
            OutboxIntentType.CREATE_POST,
            new CreatePostPayload(
                NEGOTIATION_ID, TICKET_ID, SIGNED_TEXT, List.of(), PostType.PRIVATE)));

    verify(negotiatorClient, never()).createPost(any(), any(), any(), any(), any());
    verify(helpdeskClient, never()).downloadAttachment(any(), any());
    verify(negotiatorClient, never()).uploadAttachment(any(), any(), any(), any());
  }

  @Test
  void dispatch_createPost_withAttachments_createsPostThenDownloadsAndUploadsInOrder() {
    when(originatedPostRepository
            .findFirstByTextHashAndOrganizationExtIdAndTicketIdOrderByCreatedAtAsc(
                HashUtil.sha256Hex(SIGNED_TEXT), ORG_EXT_ID, TICKET_ID))
        .thenReturn(
            Optional.of(
                new OriginatedPost(HashUtil.sha256Hex(SIGNED_TEXT), ORG_EXT_ID, TICKET_ID)));
    var refA =
        new HelpdeskAttachmentRef("/api/v1/ticket_attachment/391/2875/668", "a.csv", "text/csv");
    var refB =
        new HelpdeskAttachmentRef("/api/v1/ticket_attachment/391/2875/669", "b.csv", "text/csv");
    when(helpdeskClient.downloadAttachment("/api/v1/ticket_attachment/391/2875/668", config))
        .thenReturn("AAA".getBytes());
    when(helpdeskClient.downloadAttachment("/api/v1/ticket_attachment/391/2875/669", config))
        .thenReturn("BBB".getBytes());

    dispatcher.dispatch(
        intent(
            OutboxIntentType.CREATE_POST,
            new CreatePostPayload(
                NEGOTIATION_ID, TICKET_ID, SIGNED_TEXT, List.of(refA, refB), PostType.PRIVATE)));

    var inOrder = inOrder(negotiatorClient, helpdeskClient);
    inOrder
        .verify(negotiatorClient)
        .createPost(
            eq(NEGOTIATION_ID), eq(SIGNED_TEXT), eq(ORG_EXT_ID), eq(PostType.PRIVATE), eq(config));
    inOrder
        .verify(helpdeskClient)
        .downloadAttachment("/api/v1/ticket_attachment/391/2875/668", config);
    inOrder
        .verify(negotiatorClient)
        .uploadAttachment(
            eq(NEGOTIATION_ID),
            argThat(
                (Attachment a) ->
                    "a.csv".equals(a.filename())
                        && "text/csv".equals(a.contentType())
                        && new String(a.content()).equals("AAA")),
            eq(ORG_EXT_ID),
            eq(config));
    inOrder
        .verify(helpdeskClient)
        .downloadAttachment("/api/v1/ticket_attachment/391/2875/669", config);
    inOrder
        .verify(negotiatorClient)
        .uploadAttachment(
            eq(NEGOTIATION_ID),
            argThat((Attachment a) -> "b.csv".equals(a.filename())),
            eq(ORG_EXT_ID),
            eq(config));
  }

  @Test
  void dispatch_createPost_publicWithAttachments_uploadsAttachmentsUnscoped() {
    when(originatedPostRepository
            .findFirstByTextHashAndOrganizationExtIdAndTicketIdOrderByCreatedAtAsc(
                HashUtil.sha256Hex(SIGNED_TEXT), ORG_EXT_ID, TICKET_ID))
        .thenReturn(
            Optional.of(
                new OriginatedPost(HashUtil.sha256Hex(SIGNED_TEXT), ORG_EXT_ID, TICKET_ID)));
    var ref =
        new HelpdeskAttachmentRef("/api/v1/ticket_attachment/391/2875/668", "a.csv", "text/csv");
    when(helpdeskClient.downloadAttachment("/api/v1/ticket_attachment/391/2875/668", config))
        .thenReturn("AAA".getBytes());

    dispatcher.dispatch(
        intent(
            OutboxIntentType.CREATE_POST,
            new CreatePostPayload(
                NEGOTIATION_ID, TICKET_ID, SIGNED_TEXT, List.of(ref), PostType.PUBLIC)));

    verify(negotiatorClient)
        .uploadAttachment(
            eq(NEGOTIATION_ID),
            argThat((Attachment a) -> "a.csv".equals(a.filename())),
            isNull(),
            eq(config));
  }

  @Test
  void dispatch_createTicket_callsHelpdeskAndReturnsMappings() {
    var ref = new ResourceMappingRef("r-1", RESOURCE_SOURCE_ID, ORG_ID);
    var payload =
        new CreateTicketPayload(
            NEGOTIATION_ID,
            "title",
            "APPROVED",
            "SUBMITTED",
            "body",
            List.of(),
            List.of(ref),
            List.of());
    when(helpdeskClient.createTicket(any(), eq(config), any())).thenReturn(TICKET_ID);
    when(attachmentForwardingService.getNegotiationPayloadAttachmentsToForward(
            eq(NEGOTIATION_ID), eq(List.of()), eq(config), eq(Set.of())))
        .thenReturn(List.of());

    DispatchResult result = dispatcher.dispatch(intent(OutboxIntentType.CREATE_TICKET, payload));

    verify(helpdeskClient)
        .createTicket(any(), eq(config), eq(IdempotencyKey.fromOutboxRowId(ROW_ID)));
    verify(ticketMappingRepository, never()).save(any());
    verify(helpdeskClient, never()).addComment(any(), any(), any(), any(), any());
    assertEquals(1, result.ticketMappings().size());
    assertEquals(TICKET_ID, result.ticketMappings().getFirst().getId().getHelpdeskTicketId());
    assertTrue(result.forwardedAttachments().isPresent());
    assertEquals(TICKET_ID, result.forwardedAttachments().get().ticketId());
    assertTrue(result.followUpIntents().isEmpty());
  }

  @Test
  void dispatch_createTicket_emitsInitialBacklogAsAddCommentChildrenInsteadOfPostingInline()
      throws Exception {
    var ref = new ResourceMappingRef("r-1", RESOURCE_SOURCE_ID, ORG_ID);
    var payload =
        new CreateTicketPayload(
            NEGOTIATION_ID,
            "title",
            "APPROVED",
            "SUBMITTED",
            "body",
            List.of(),
            List.of(ref),
            List.of("first post", "second post"));
    when(helpdeskClient.createTicket(any(), eq(config), any())).thenReturn(TICKET_ID);
    when(attachmentForwardingService.getNegotiationPayloadAttachmentsToForward(
            eq(NEGOTIATION_ID), eq(List.of()), eq(config), eq(Set.of())))
        .thenReturn(List.of());

    DispatchResult result = dispatcher.dispatch(intent(OutboxIntentType.CREATE_TICKET, payload));

    verify(helpdeskClient, never()).addComment(any(), any(), any(), any(), any());
    assertEquals(2, result.followUpIntents().size());
    var first = result.followUpIntents().getFirst();
    assertEquals(OutboxIntentType.ADD_COMMENT, first.outboxIntentType());
    assertEquals(TargetKind.TICKET, first.targetKind());
    assertEquals(TICKET_ID, first.targetId());
    assertEquals(NEGOTIATION_ID, first.negotiationId());
    assertEquals(ORG_EXT_ID, first.organizationExtId());
    assertEquals(
        "first post", objectMapper.readValue(first.payloadJson(), AddCommentPayload.class).text());
    assertEquals(
        "second post",
        objectMapper
            .readValue(result.followUpIntents().get(1).payloadJson(), AddCommentPayload.class)
            .text());
  }

  @Test
  void dispatch_linkTickets_callsHelpdeskLinkWhenTwoTicketsResolved() {
    var payload = new LinkTicketsPayload(NEGOTIATION_ID, List.of("r-1", "r-2"));
    var mapping1 =
        new TicketMapping(
            new TicketMappingId(NEGOTIATION_ID, "ticket-1", "r-1"), "r-1", ORG_ID, ORG_EXT_ID);
    var mapping2 =
        new TicketMapping(
            new TicketMappingId(NEGOTIATION_ID, "ticket-2", "r-2"), "r-2", ORG_ID, ORG_EXT_ID);
    when(ticketMappingRepository.findByIdNegotiationIdAndResourceSourceId(NEGOTIATION_ID, "r-1"))
        .thenReturn(Optional.of(mapping1));
    when(ticketMappingRepository.findByIdNegotiationIdAndResourceSourceId(NEGOTIATION_ID, "r-2"))
        .thenReturn(Optional.of(mapping2));

    dispatcher.dispatch(intent(OutboxIntentType.LINK_TICKETS, payload));

    verify(helpdeskClient).linkRelatedTickets(List.of("ticket-1", "ticket-2"), config);
  }

  @Test
  void dispatch_linkTickets_singleTicketResolved_doesNotCallLink() {
    var payload = new LinkTicketsPayload(NEGOTIATION_ID, List.of("r-1", "r-2"));
    var mapping =
        new TicketMapping(
            new TicketMappingId(NEGOTIATION_ID, TICKET_ID, "r-1"), "r-1", ORG_ID, ORG_EXT_ID);
    when(ticketMappingRepository.findByIdNegotiationIdAndResourceSourceId(NEGOTIATION_ID, "r-1"))
        .thenReturn(Optional.of(mapping));
    when(ticketMappingRepository.findByIdNegotiationIdAndResourceSourceId(NEGOTIATION_ID, "r-2"))
        .thenReturn(Optional.empty());

    dispatcher.dispatch(intent(OutboxIntentType.LINK_TICKETS, payload));

    verify(helpdeskClient, never()).linkRelatedTickets(any(), any());
  }

  @Test
  void
      dispatch_linkTickets_noMappingsFound_createTicketPending_throwsPendingTicketCreationException() {
    var payload = new LinkTicketsPayload(NEGOTIATION_ID, List.of("r-1", "r-2"));
    when(ticketMappingRepository.findByIdNegotiationIdAndResourceSourceId(any(), any()))
        .thenReturn(Optional.empty());
    when(pendingTicketCreationCache.isTracked(NEGOTIATION_ID)).thenReturn(true);

    assertThrows(
        PendingTicketCreationException.class,
        () -> dispatcher.dispatch(intent(OutboxIntentType.LINK_TICKETS, payload)));
  }

  @Test
  void dispatch_linkTickets_noMappingsFound_createTicketNotPending_skips() {
    var payload = new LinkTicketsPayload(NEGOTIATION_ID, List.of("r-1", "r-2"));
    when(ticketMappingRepository.findByIdNegotiationIdAndResourceSourceId(any(), any()))
        .thenReturn(Optional.empty());
    when(pendingTicketCreationCache.isTracked(NEGOTIATION_ID)).thenReturn(false);

    dispatcher.dispatch(intent(OutboxIntentType.LINK_TICKETS, payload));

    verify(helpdeskClient, never()).linkRelatedTickets(any(), any());
  }

  @Test
  void dispatch_addComment_callsHelpdeskWithTextAndType() {
    var payload = new AddCommentPayload("Hello ticket", CommentType.PLAIN_TEXT);

    dispatcher.dispatch(ticketIntent(OutboxIntentType.ADD_COMMENT, payload));

    verify(helpdeskClient)
        .addComment(
            eq(TICKET_ID),
            eq("Hello ticket"),
            eq(CommentType.PLAIN_TEXT),
            eq(config),
            eq(IdempotencyKey.fromOutboxRowId(ROW_ID)));
  }

  @Test
  void dispatch_addSystemComment_callsHelpdeskWithMessage() {
    var payload = new AddSystemCommentPayload("Status changed to Paused");

    dispatcher.dispatch(ticketIntent(OutboxIntentType.ADD_SYSTEM_COMMENT, payload));

    verify(helpdeskClient)
        .addSystemComment(
            eq(TICKET_ID),
            eq("Status changed to Paused"),
            eq(config),
            eq(IdempotencyKey.fromOutboxRowId(ROW_ID)));
  }

  @Test
  void dispatch_setNegotiationState_callsHelpdeskUpdateNegotiationState() {
    var payload = new SetStatePayload("negotiationState", "PAUSED");

    dispatcher.dispatch(ticketIntent(OutboxIntentType.SET_NEGOTIATION_STATE, payload));

    verify(helpdeskClient).updateNegotiationState(eq(TICKET_ID), eq("PAUSED"), eq(config));
  }

  @Test
  void dispatch_setResourceState_callsHelpdeskUpdateResourceState() {
    var payload = new SetStatePayload("resourceState", "CHECKING_AVAILABILITY");

    dispatcher.dispatch(ticketIntent(OutboxIntentType.SET_RESOURCE_STATE, payload));

    verify(helpdeskClient)
        .updateResourceState(eq(TICKET_ID), eq("CHECKING_AVAILABILITY"), eq(config));
  }

  @Test
  void dispatch_setTicketState_callsHelpdeskUpdateTicketState() {
    var payload = new SetStatePayload("ticketState", "closed");

    dispatcher.dispatch(ticketIntent(OutboxIntentType.SET_TICKET_STATE, payload));

    verify(helpdeskClient).updateTicketState(eq(TICKET_ID), eq("closed"), eq(config));
  }

  private OutboxIntent ticketIntent(OutboxIntentType type, Object payload) {
    OutboxIntent intent =
        new OutboxIntent(
            1L,
            type,
            TargetKind.TICKET.name(),
            TICKET_ID,
            NEGOTIATION_ID,
            ORG_EXT_ID,
            serialize(payload));
    intent.setRowId(ROW_ID);
    return intent;
  }

  private TicketMapping ticketMapping() {
    return new TicketMapping(
        new TicketMappingId(NEGOTIATION_ID, TICKET_ID, "101"),
        RESOURCE_SOURCE_ID,
        ORG_ID,
        ORG_EXT_ID);
  }

  private TicketMapping mapping(String ticketId, String resourceId) {
    return new TicketMapping(
        new TicketMappingId(NEGOTIATION_ID, ticketId, resourceId),
        RESOURCE_SOURCE_ID,
        ORG_ID,
        ORG_EXT_ID);
  }

  private OutboxIntent intent(OutboxIntentType type, Object payload) {
    OutboxIntent intent =
        new OutboxIntent(
            1L,
            type,
            TargetKind.NEGOTIATION.name(),
            NEGOTIATION_ID,
            NEGOTIATION_ID,
            ORG_EXT_ID,
            serialize(payload));
    intent.setRowId(ROW_ID);
    return intent;
  }

  private String serialize(Object payload) {
    try {
      return objectMapper.writeValueAsString(payload);
    } catch (JsonProcessingException e) {
      throw new RuntimeException(e);
    }
  }
}
