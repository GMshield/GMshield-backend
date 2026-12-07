package io.github.gmshield.administration.web;

import io.github.gmshield.accounts.service.AccountList;
import io.github.gmshield.accounts.service.AutomaticBlock;
import io.github.gmshield.administration.service.AccountReads;
import io.github.gmshield.administration.service.ServerReads;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The accounts and the server for administrators (Story 9.5), behind {@link AdministratorFilter}: read only. */
@RestController
@Tag(name = "administration")
class DashboardController {

    static final String ACCOUNTS = AdministratorFilter.ROUTES + "/accounts";
    static final String SERVER = AdministratorFilter.ROUTES + "/server";
    private static final String REFUSALS = "request.not_found (404) for any other account, as for an unknown address."
            + " session.required (401) without a session, session.renewal_required (401) when the token must be renewed"
            + " first";

    private final AccountReads accounts;
    private final ServerReads server;

    DashboardController(AccountReads accounts, ServerReads server) {
        this.accounts = accounts;
        this.server = server;
    }

    @Schema(name = "AutomaticBlockEvent", requiredProperties = {"at", "limit"})
    record BlockEvent(
            @Schema(description = "When it happened") Instant at,
            @Schema(description = "The limit that refused it: file_size, storage, pages or questions; null when the"
                    + " block's kind is not limit", nullable = true, example = "storage") String limit) {
    }

    @Schema(name = "AutomaticBlock", requiredProperties = {"kind", "count", "events", "startedAt", "endsAt"})
    record Block(
            @Schema(description = "limit (refused by a limit), upload (rejected files) or rate (requests over the"
                    + " account's rate)", example = "limit") String kind,
            @Schema(description = "How many events were counted", example = "20") long count,
            @Schema(description = "The last 10 events, oldest first") List<BlockEvent> events,
            @Schema(description = "When the account was blocked") Instant startedAt,
            @Schema(description = "When the block ends by itself") Instant endsAt) {

        static Block of(AutomaticBlock block) {
            return block == null ? null : new Block(block.kind(), block.count(), block.events().stream()
                    .map(event -> new BlockEvent(event.at(), event.limit())).toList(), block.startedAt(), block.endsAt());
        }
    }

    @Schema(name = "AdministrationAccount", requiredProperties = {"id", "username", "tier", "state", "createdAt",
        "lastActivityAt", "automaticBlock", "storageBytes", "questions", "costNanos"})
    record AccountItem(
            @Schema(description = "The account's id") UUID id,
            @Schema(description = "Its username; null while it is being deleted, and when the account cannot be read",
                    nullable = true, example = "mestre_ana") String username,
            @Schema(description = "ordinary or allowlisted; null when the account cannot be read", nullable = true,
                    example = "ordinary") String tier,
            @Schema(description = "active, unconfirmed, blocked or deleting; null when the account cannot be read",
                    nullable = true, example = "active") String state,
            @Schema(description = "When it was created") Instant createdAt,
            @Schema(description = "When it last made a signed-in request, stored at most once a minute; null when it made"
                    + " none since contract 1.81.0", nullable = true) Instant lastActivityAt,
            @Schema(description = "Why and until when it is blocked automatically (contract 1.84.0); null when it is not",
                    nullable = true) Block automaticBlock,
            @Schema(description = "The bytes it stores, as its storage limit counts them", example = "1048576")
            long storageBytes,
            @Schema(description = "Its questions this month (America/Sao_Paulo)", example = "12") long questions,
            @Schema(description = "Its AI cost this month (UTC), in whole nano-dollars", example = "1234567890")
            String costNanos) {

        static AccountItem of(AccountReads.Item item) {
            AccountList.Item account = item.account();
            return new AccountItem(account.id(), account.username(), account.tier(), account.state(),
                    account.createdAt(), account.lastActivityAt(), Block.of(account.automaticBlock()),
                    item.use().storageBytes(), item.use().questions(), Long.toString(item.use().costNanos()));
        }
    }

    @Schema(name = "AdministrationAccountPage", requiredProperties = {"items", "total"})
    record AccountPage(
            @Schema(description = "The accounts, newest first") List<AccountItem> items,
            @Schema(description = "How many accounts match in all", example = "42") long total) {
    }

    @Schema(name = "ServerJobs", requiredProperties = {"waiting", "running", "failed"})
    record Jobs(
            @Schema(description = "Ingestion jobs waiting, those offered included") long waiting,
            @Schema(description = "Ingestion jobs running") long running,
            @Schema(description = "Ingestion jobs that failed in the last 7 days") long failed) {
    }

    @Schema(name = "ServerDisk", requiredProperties = {"totalBytes", "usedBytes", "usedPercent"})
    record Disk(
            @Schema(description = "The size of the file store's disk") long totalBytes,
            @Schema(description = "What is used of it") long usedBytes,
            @Schema(description = "The percent that refuses uploads when the disk is too full") int usedPercent) {
    }

    @Schema(name = "ServerMemory", requiredProperties = {"totalBytes", "usedBytes"})
    record Memory(
            @Schema(description = "The memory of the whole server") long totalBytes,
            @Schema(description = "What is not available of it") long usedBytes) {
    }

    @Schema(name = "AdministrationServer", requiredProperties = {"jobs", "disk", "memory", "costNanos", "spendingCeiling",
        "spendingLevel"})
    record ServerView(
            Jobs jobs,
            @Schema(description = "Null when it cannot be read", nullable = true) Disk disk,
            @Schema(description = "Null when it cannot be read", nullable = true) Memory memory,
            @Schema(description = "The installation's AI cost this month (UTC), in whole nano-dollars",
                    example = "1234567890") String costNanos,
            @Schema(description = "The monthly spending ceiling in US dollar cents (contract 1.86.0); null for none",
                    nullable = true, example = "5000") Long spendingCeiling,
            @Schema(description = "How much of the ceiling that cost is (contract 1.86.0): none (no ceiling), normal,"
                    + " warning (from 80%) or reached (from 100%: every account gets the lightweight model)",
                    example = "normal") String spendingLevel) {

        static ServerView of(ServerReads.State state) {
            return new ServerView(
                    new Jobs(state.jobs().waiting(), state.jobs().running(), state.jobs().failed()),
                    state.disk() == null ? null : new Disk(state.disk().totalBytes(), state.disk().usedBytes(),
                            state.disk().usedPercent()),
                    state.memory() == null ? null : new Memory(state.memory().totalBytes(), state.memory().usedBytes()),
                    Long.toString(state.spending().costNanos()), state.spending().ceilingCents(),
                    state.spending().level().code());
        }
    }

    @GetMapping(path = ACCOUNTS, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "listAdministrationAccounts", summary = "Every account, newest first by creation then id,"
            + " with what it uses (contract 1.81.0), for administrators. request.invalid (400) for a limit, offset, tier"
            + " or state outside its form; a username no account has answers an empty page. " + REFUSALS,
            parameters = {
                @Parameter(name = AdministratorFilter.SESSION, in = ParameterIn.HEADER,
                        description = "The session token", schema = @Schema(type = "string")),
                @Parameter(name = "account", in = ParameterIn.QUERY, description = "Only the account with exactly this"
                        + " username, whatever its case", schema = @Schema(type = "string")),
                @Parameter(name = "tier", in = ParameterIn.QUERY, description = "Only this tier", schema =
                        @Schema(type = "string", allowableValues = {"ordinary", "allowlisted"})),
                @Parameter(name = "state", in = ParameterIn.QUERY, description = "Only this state", schema =
                        @Schema(type = "string", allowableValues = {"active", "unconfirmed", "blocked", "deleting"})),
                @Parameter(name = "limit", in = ParameterIn.QUERY, description = "At most this many, 1 to 50",
                        schema = @Schema(type = "integer", format = "int32", minimum = "1", maximum = "50",
                                defaultValue = "20")),
                @Parameter(name = "offset", in = ParameterIn.QUERY, description = "How many to skip, 0 to 100000, for a"
                        + " numbered page", schema = @Schema(type = "integer", format = "int32", minimum = "0",
                                maximum = "100000", defaultValue = "0"))})
    ResponseEntity<AccountPage> accounts(
            @Parameter(hidden = true) @RequestParam(value = "account", required = false) String account,
            @Parameter(hidden = true) @RequestParam(value = "tier", required = false) String tier,
            @Parameter(hidden = true) @RequestParam(value = "state", required = false) String state,
            @Parameter(hidden = true) @RequestParam(value = "limit", required = false) String limit,
            @Parameter(hidden = true) @RequestParam(value = "offset", required = false) String offset) {
        if ((tier != null && !AccountList.validTier(tier)) || (state != null && !AccountList.validState(state))) {
            throw PageNumbers.invalid();
        }
        AccountReads.Page page = accounts.page(account, tier, state, PageNumbers.offset(offset), PageNumbers.limit(limit));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new AccountPage(page.items().stream().map(AccountItem::of).toList(), page.total()));
    }

    @GetMapping(path = SERVER, produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "readAdministrationServer", summary = "The installation's jobs, disk, memory and AI cost"
            + " (contract 1.81.0), and the spending ceiling with its level (contract 1.86.0), for administrators. " + REFUSALS,
            parameters = @Parameter(name = AdministratorFilter.SESSION, in = ParameterIn.HEADER,
                    description = "The session token", schema = @Schema(type = "string")))
    ResponseEntity<ServerView> server() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ServerView.of(server.state()));
    }
}
