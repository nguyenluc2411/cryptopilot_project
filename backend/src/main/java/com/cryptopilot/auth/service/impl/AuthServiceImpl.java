package com.cryptopilot.auth.service.impl;

import com.cryptopilot.admin.SystemSettingApi;
import com.cryptopilot.auth.PasswordPolicy;
import com.cryptopilot.auth.config.TokenProperties;
import com.cryptopilot.auth.entity.UserToken;
import com.cryptopilot.auth.event.PasswordResetTokenIssued;
import com.cryptopilot.auth.event.VerificationTokenIssued;
import com.cryptopilot.auth.model.IssuedSession;
import com.cryptopilot.auth.model.enums.TokenType;
import com.cryptopilot.auth.repository.UserTokenRepository;
import com.cryptopilot.auth.repository.VerificationResendRepository;
import com.cryptopilot.auth.service.AuthService;
import com.cryptopilot.auth.service.LiveSessions;
import com.cryptopilot.common.exception.BusinessException;
import com.cryptopilot.common.exception.ErrorCode;
import com.cryptopilot.common.exception.RetryLaterException;
import com.cryptopilot.common.lock.UserLock;
import com.cryptopilot.common.util.UuidV7;
import com.cryptopilot.user.LoginCredentials;
import com.cryptopilot.user.UserApi;
import com.cryptopilot.user.UserSummary;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The identity use cases that need no session of their own: registration and email verification
 * (UC-01, UC-02) and the resend between them, then signing in, renewing a session and signing out
 * (UC-03, UC-05).
 *
 * <h2>Sessions</h2>
 *
 * <p>A sign-in produces two tokens with different jobs. The access token is a signed JWT the client
 * sends with every request: short-lived, readable by whoever holds it, and checked without a database
 * read. The refresh token is a random 256-bit value stored only as a digest, presented to one
 * endpoint, and exchanged for a new pair — it is the only thing that can extend a session, which is
 * why it and not the access token is what logging out and BR-06 revoke.
 *
 * <p>Rotation is what makes a long-lived refresh token safe to hand out (TECHNICAL_DESIGN 7.15).
 * Every redemption retires the token it used and issues a successor in the same family, so a value
 * works exactly once. A retired value presented again therefore means two copies existed, and since
 * there is no way to tell the legitimate holder from whoever took a copy, the whole family is revoked
 * and both are sent back to the sign-in form. That is the detection an unrotated refresh token cannot
 * offer at all: a stolen one would be indistinguishable from the real one for its whole lifetime.
 *
 * <h2>Transactions</h2>
 *
 * <p>The boundary is here. The controller knows nothing about how many tables a request touches and
 * the repositories each see one; only a use case knows what has to commit together. Three methods
 * write:
 *
 * <ul>
 *   <li>{@link #register} writes the account and its profile — through {@code user}, which owns
 *       those tables — and the verification token, in one transaction. A failure anywhere leaves no
 *       account, no profile and no token.
 *   <li>{@link #verifyEmail} writes {@code user_token} (the token is spent) and
 *       {@code user_account} (the address is verified). Spending a link without verifying the
 *       address would burn it for nothing, so the two commit together.
 *   <li>{@link #resendVerification} stops the previous links working and writes a new one, which
 *       SRS 3.2.2 requires to happen as one step.
 *   <li>{@link #refresh} retires a token and inserts its successor, which have to commit together or
 *       a client is left holding a value that has been spent and no replacement. {@link
 *       #refreshFromCookie} does the same for the web client.
 *   <li>{@link #logout} revokes a family.
 * </ul>
 *
 * <p>{@link #login} is the exception and is deliberately not transactional. Its one write on the
 * failure path — BR-03's counter — has to survive the refusal that follows it, so it commits in a
 * transaction of its own inside the {@code user} module; wrapping the whole sign-in in one would put
 * that counter back in the transaction the rejection rolls back.
 *
 * <h2>Passwords</h2>
 *
 * <p>A raw password reaches two methods — one to be encoded and stored, one to be compared against
 * what was stored — and is handed to the configured encoder in both. It is not referenced again. It is not logged, not put in an exception
 * message, not returned in a response, and never crosses into {@code user}, which receives the hash
 * and has no idea what produced it.
 *
 * <h2>The link</h2>
 *
 * <p>The token is 256 random bits from a secure generator; the database stores only its digest.
 * The value itself leaves this class once, in the event that carries the mail, and is published
 * only after the transaction commits — SRS UC-01 is explicit that a mail that fails to send must
 * leave the account in place, and a mail sent for a transaction that then rolls back cannot be
 * recalled.
 *
 * <p>Every instant comes from the injected clock. The 24 hours of BR-01 is added to
 * {@code clock.instant()}, and the expiry is compared by the entity against an instant this class
 * passes in, so a test can place a request exactly on either side of the boundary.
 *
 * <p>Rule: BR-01, BR-02, BR-03, BR-05, BR-06; SRS UC-01, UC-02, UC-03, UC-05, sections 3.2.1, 3.2.2
 * and 3.2.3; messages MSG03, MSG04, MSG05, MSG06, MSG07, MSG08, MSG09, MSG10, MSG11, MSG44;
 * TECHNICAL_DESIGN sections 5.3 and 7.15.
 *
 * <p>Reference: Evans, E. (2003). <i>Domain-Driven Design</i>. Addison-Wesley, ch. 4 (an
 * application service is the use-case boundary and holds no business rules of its own).
 * <p>Reference: Fowler, M. (2002). <i>Patterns of Enterprise Application Architecture</i>.
 * Addison-Wesley ("Service Layer"; "Unit of Work").
 * <p>Reference: Vernon, V. (2013). <i>Implementing Domain-Driven Design</i>. Addison-Wesley, ch. 14
 * (publish a domain event once the fact it names is committed).
 * <p>Reference: OWASP Application Security Verification Standard v4, sections 2.1, 2.5 and 3.2.
 * <p>Reference: Lodderstedt, T., Bradley, J., Labunets, A. &amp; Fett, D. (2025). <i>OAuth 2.0
 * Security Best Current Practice</i>, RFC 9700, section 4.14.2 (refresh token rotation: a replayed
 * token is detected by the server and the whole chain issued to that client is revoked).
 * <p>Reference: Lodderstedt, T., McGloin, M. &amp; Hunt, P. (2013). RFC 6819, <i>OAuth 2.0 Threat
 * Model and Security Considerations</i>, section 5.2.2.3 (refresh token replay detection: bind
 * successive tokens to one chain so that reuse of a retired one is noticed and the chain revoked).
 */
@Service
public class AuthServiceImpl implements AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    /**
     * BR-01: a verification link is valid for 24 hours. The rule states the number and never calls
     * it configurable, so it lives beside the rule rather than in {@code system_setting}, which
     * holds the values an administrator may change without approval. Changing this is changing
     * BR-01.
     */
    static final Duration VERIFICATION_TOKEN_LIFETIME = Duration.ofHours(24);

    /**
     * BR-04: a password reset link is valid for 30 minutes. Beside the rule for the same reason
     * BR-01's twenty-four hours are: the rule states the number and never calls it configurable, so
     * it is not something an administrator may change from {@code system_setting}. It is far shorter
     * than a verification link because of what presenting it does - one proves an address, the other
     * sets a password.
     */
    static final Duration PASSWORD_RESET_TOKEN_LIFETIME = Duration.ofMinutes(30);

    /**
     * BR-65: the seconds between two verification mails to one address, 60 by default. A system setting, as SRS
     * 3.11.8 lists the resend limits among them, so a change on SCR-43 applies to the next request.
     */
    static final String RESEND_MIN_INTERVAL_SECONDS = "RESEND_MIN_INTERVAL_SECONDS";

    /** BR-65: the verification mails to one address in any rolling 24 hours, 5 by default; a system setting too. */
    static final String RESEND_MAX_PER_24_HOURS = "RESEND_MAX_PER_24_HOURS";

    /** BR-65: the window the cap is counted over, rolling rather than a calendar day. */
    static final Duration RESEND_WINDOW = Duration.ofHours(24);

    /**
     * The detail text of every refusal that means "this is not a live session", whichever of the four
     * reasons applies. One constant, so the four responses are identical byte for byte.
     */
    static final String SESSION_OVER_DETAIL = "the refresh token presented is not a live session";

    /**
     * How long after its retirement the web client's cookie token is still exchanged. Long enough for a
     * page reloaded while its refresh was on the way, short because a stolen copy works for as long.
     */
    static final Duration COOKIE_REUSE_GRACE = Duration.ofSeconds(10);

    /** The scope of the per-user lock the cookie refreshes of one account run under. */
    private static final String REFRESH_LOCK_SCOPE = "auth-cookie-refresh";

    private final UserApi users;
    private final UserTokenRepository tokens;
    private final VerificationResendRepository resendAttempts;
    private final SecureTokenFactory tokenFactory;
    private final FamilyRevoker familyRevoker;
    private final LiveSessions liveSessions;
    private final AccessTokenIssuer accessTokens;
    private final TokenProperties tokenProperties;
    private final PasswordEncoder passwordEncoder;
    private final ApplicationEventPublisher events;
    private final SystemSettingApi settings;
    private final UserLock locks;
    private final Clock clock;

    /**
     * A hash of a value nobody knows, compared against when no account holds the address offered.
     *
     * <p>Counting failures per account makes a sign-in endpoint a way of asking whether an address is
     * registered, if an unknown address is answered without doing the work a known one costs: bcrypt
     * at strength 12 takes tens of milliseconds and returning before it is measurable from outside.
     * So an unknown address is compared against this, the comparison fails as it was always going to,
     * and the two paths cost the same.
     *
     * <p>Generated once per application start from a fresh random value, and never stored anywhere.
     * A constant in the source would be a hash of a password somebody chose, and the whole point is
     * that no password matches it.
     */
    private final String hashOfNothing;

    AuthServiceImpl(
            UserApi users,
            UserTokenRepository tokens,
            VerificationResendRepository resendAttempts,
            SecureTokenFactory tokenFactory,
            FamilyRevoker familyRevoker,
            LiveSessions liveSessions,
            AccessTokenIssuer accessTokens,
            TokenProperties tokenProperties,
            PasswordEncoder passwordEncoder,
            ApplicationEventPublisher events,
            SystemSettingApi settings,
            UserLock locks,
            Clock clock) {
        this.users = users;
        this.tokens = tokens;
        this.resendAttempts = resendAttempts;
        this.tokenFactory = tokenFactory;
        this.familyRevoker = familyRevoker;
        this.liveSessions = liveSessions;
        this.accessTokens = accessTokens;
        this.tokenProperties = tokenProperties;
        this.passwordEncoder = passwordEncoder;
        this.events = events;
        this.settings = settings;
        this.locks = locks;
        this.clock = clock;
        this.hashOfNothing = passwordEncoder.encode(tokenFactory.newToken());
    }

    /**
     * Creates an account, its profile and a verification link (SRS UC-01).
     *
     * <p>The order is deliberate: the password is checked before anything is written, so a request
     * that was never going to succeed costs no insert, and the address is checked by {@code user},
     * which owns the constraint that actually decides it.
     *
     * @throws BusinessException {@code PASSWORD_POLICY_VIOLATION} (MSG03) or
     *     {@code EMAIL_ALREADY_REGISTERED} (MSG04)
     */
    @Transactional
    public void register(String email, String rawPassword, String displayName) {
        PasswordPolicy.requireCompliant(rawPassword);
        UserSummary account = users.registerTrader(email, passwordEncoder.encode(rawPassword), displayName);
        issueVerificationToken(account);
        // The registration mail starts BR-65's cooldown but is not one of the five resends (R107-1).
        resendAttempts.recordRegistration(
                UuidV7.next(), tokenFactory.digestOf(VerificationResendLimit.normalised(email)), clock.instant());
        log.info("Registered account {}", account.userId());
    }

    /**
     * Verifies an address from the link that was mailed out (SRS UC-02).
     *
     * <p>The presented value is hashed and the digest is looked up, together with the kind, so a
     * password reset link cannot verify an address. Unknown, already used and expired all answer
     * MSG07 and are indistinguishable on purpose: telling them apart would say whether a link ever
     * existed. The entity decides "used" and "expired"; this method only supplies the instant.
     *
     * @throws BusinessException {@code TOKEN_INVALID_OR_EXPIRED} (MSG07)
     */
    @Transactional
    public void verifyEmail(String presentedToken) {
        Instant now = clock.instant();
        UserToken token = tokens.findByTokenHashAndTokenType(
                        tokenFactory.digestOf(presentedToken), TokenType.EMAIL_VERIFICATION)
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.TOKEN_INVALID_OR_EXPIRED, "no verification token matches the presented value"));

        token.markUsed(now);
        tokens.save(token);
        users.markEmailVerified(token.getUserId(), now);
        log.info("Verified the address of account {}", token.getUserId());
    }

    /**
     * Sends the verification link again (SRS UC-02, section 3.2.2).
     *
     * <p>BR-65 is counted per submitted address, whether or not an account holds it (D-57, A-36 (2)):
     * every accepted request is recorded under the hash of the normalised address before the account is
     * looked up, so an unknown, a verified and an unverified address meet the same limit and the 429
     * says nothing about which one it was. Only an unverified account gets a new link, which stops the
     * previous unused ones.
     *
     * <p>Count and record run under a transaction-scoped lock on the address, so two concurrent
     * requests cannot both pass the last free place. A refused request records nothing, which keeps
     * {@code retryAfter} exact.
     *
     * <p>The registration mail also starts the cooldown (D-57), so for 60 s after registering an address
     * answers 429; registering already tells that the address is taken (MSG04). Timing still differs (A-29).
     *
     * @throws RetryLaterException {@code VERIFICATION_RESEND_LIMITED} (MSG46) with the seconds to wait
     */
    @Transactional
    public void resendVerification(String email) {
        Instant now = clock.instant();
        String addressHash = tokenFactory.digestOf(VerificationResendLimit.normalised(email));
        resendAttempts.lock(addressHash);
        Duration interval = Duration.ofSeconds(settings.integer(RESEND_MIN_INTERVAL_SECONDS));
        Duration byTheLimit = VerificationResendLimit.waitBeforeNext(
                resendAttempts.requestedAfter(addressHash, now.minus(RESEND_WINDOW)),
                now,
                interval,
                settings.integer(RESEND_MAX_PER_24_HOURS),
                RESEND_WINDOW);
        Duration byTheCooldown = VerificationResendLimit.waitAfterLastSend(
                resendAttempts.lastSentAt(addressHash).orElse(null), now, interval);
        Duration wait = byTheLimit.compareTo(byTheCooldown) >= 0 ? byTheLimit : byTheCooldown;
        if (!wait.isZero()) {
            throw new RetryLaterException(
                    ErrorCode.VERIFICATION_RESEND_LIMITED,
                    "the verification resend limit of this address is reached",
                    VerificationResendLimit.secondsRoundedUp(wait));
        }
        resendAttempts.record(UuidV7.next(), addressHash, now);

        Optional<UserSummary> found = users.findByEmail(email.strip());
        if (found.isEmpty() || found.get().emailVerified()) {
            return;
        }
        UserSummary account = found.get();
        tokens.invalidateUnused(account.userId(), TokenType.EMAIL_VERIFICATION, now);
        issueVerificationToken(account);
    }

    // ------------------------------------------------------------------- UC-03, UC-05

    /**
     * Signs an account in and opens a session (SRS UC-03, section 3.2.3).
     *
     * <p>The work is done in an order that keeps an endpoint taking an address from answering
     * questions about it. Every request costs one bcrypt verification, against the stored hash when an
     * account holds the address and against {@link #hashOfNothing} when none does, so the two are not
     * distinguishable by how long the answer takes. Only then does the {@code user} module apply
     * BR-03, BR-06 and BR-01 and decide which of MSG08, MSG09, MSG10 and MSG11 the holder sees — the
     * rules and the writes they make are about an account, so they live with the accounts.
     *
     * <p>The raw password reaches the encoder and nothing else. It is not logged, not put in an
     * exception message, not returned, and never crosses into {@code user}.
     *
     * @param rememberMe SRS 3.2.3: thirty days instead of seven for the refresh token. It changes
     *     nothing about the access token, which is fifteen minutes either way.
     * @throws BusinessException {@code INVALID_CREDENTIALS} (MSG08),
     *     {@code LOGIN_TEMPORARILY_LOCKED} (MSG09), {@code ACCOUNT_NOT_ACTIVE} (MSG10) or
     *     {@code EMAIL_NOT_VERIFIED} (MSG11)
     */
    public IssuedSession login(String email, String rawPassword, boolean rememberMe) {
        Instant now = clock.instant();
        Optional<LoginCredentials> credentials = users.findCredentialsByEmail(email);
        boolean passwordMatched = passwordEncoder.matches(
                rawPassword, credentials.map(LoginCredentials::passwordHash).orElse(hashOfNothing));

        if (credentials.isEmpty()) {
            log.info("Sign-in refused: no account holds the address offered");
            throw new BusinessException(ErrorCode.INVALID_CREDENTIALS, UserApi.WRONG_CREDENTIALS_DETAIL);
        }

        UserSummary account = users.recordLoginAttempt(credentials.get().userId(), passwordMatched, now);
        IssuedSession session = issueSession(account, UuidV7.next(), tokenProperties.refreshTokenTtl(rememberMe), now);
        log.info("Opened a session for account {}", account.userId());
        return session;
    }

    /**
     * Exchanges a refresh token for a new pair, retiring the one presented
     * (TECHNICAL_DESIGN 7.15).
     *
     * <p>The steps are that section's, in its order. An unknown digest, a token that has already been
     * used, an expired one and one belonging to an account that may no longer hold a session all end
     * the same way — MSG44, nothing else — because telling them apart tells whoever is presenting the
     * value how far they got.
     *
     * <p>The reuse branch is the one that matters. A token is retired the instant it is redeemed, so a
     * retired token presented again cannot be the legitimate client following the protocol; it means
     * the value existed in two places. There is no way to tell which of the two is in front of us, so
     * neither keeps the session: the whole family is revoked before the refusal is raised, and both
     * have to sign in with a password again.
     *
     * <p>The revocation commits in a transaction of its own ({@link FamilyRevoker}), and that is not
     * an optimisation. This method is transactional, so a revocation written in the same unit of work
     * as the exception that refuses the replay would be rolled back with it: the response would say
     * MSG44, the family would still be alive, and the holder of the copy would simply present the next
     * token. It is the same trap as BR-03's counter, and a test presents a retired token and then
     * checks that the sibling really stopped working.
     *
     * <p>"Remember me" survives rotation without a column of its own. The successor's window is read
     * off the token being retired: a token issued for longer than the ordinary refresh window was a
     * remembered sign-in, and its successor gets the same. Comparing windows rather than measuring one
     * exactly is what keeps this stable — seven days and thirty days are far apart, and the alternative
     * would drift by the microseconds between the two clock reads that produced the original row.
     *
     * @throws BusinessException {@code SESSION_EXPIRED} (MSG44)
     */
    @Transactional
    public IssuedSession refresh(String presentedToken) {
        Instant now = clock.instant();
        UserToken token = tokens.findByTokenHashAndTokenType(tokenFactory.digestOf(presentedToken), TokenType.REFRESH)
                .orElseThrow(() -> sessionExpired("no refresh token matches the presented value"));

        if (token.getUsedAt() != null) {
            throw reuseOf(token, now);
        }
        if (!token.isUsableAt(now)) {
            throw sessionExpired("the refresh token presented has expired");
        }

        UserSummary account = users.findForSessionRenewal(token.getUserId())
                .orElseThrow(() -> sessionExpired("account " + token.getUserId() + " may no longer hold a session"));

        // A concurrent refresh redeemed it after the read above: that is a reuse too.
        if (tokens.markUsedIfUnused(token.getId(), now) == 0) {
            throw reuseOf(token, now);
        }
        return issueSession(account, token.getTokenFamilyId(), successorWindowOf(token), now);
    }

    /**
     * {@link #refresh} with a grace period for the web client's cookie: a token retired less than
     * {@link #COOKIE_REUSE_GRACE} ago is exchanged while its family still holds an unused token.
     *
     * <p>"Still alive" and "one usable token at most" are the same statement: retiring the family's
     * unused token answers how many there were. None means the session was ended, not rotated, and the
     * presented token is refused like any other.
     *
     * <p>The refreshes of one account take turns. Without that, two late ones would both wait for the
     * same successor, and the second would find it retired without seeing the one that replaced it.
     *
     * <p>Rule: SRS 3.2.3; D-174; TECHNICAL_DESIGN 7.15.
     *
     * <p>Reference: Lodderstedt, T. et al. (2025). <i>RFC 9700: Best Current Practice for OAuth 2.0
     * Security</i>, section 4.14 (refresh token rotation and reuse detection). IETF.
     */
    @Transactional
    public IssuedSession refreshFromCookie(String presentedToken) {
        Instant now = clock.instant();
        UserToken token = tokens.findByTokenHashAndTokenType(tokenFactory.digestOf(presentedToken), TokenType.REFRESH)
                .orElseThrow(() -> sessionExpired("no refresh token matches the presented value"));
        // Read before the lock: null here and retired by the time it is redeemed below means "just now".
        Instant retiredAt = token.getUsedAt();

        if (retiredAt != null && !now.isBefore(retiredAt.plus(COOKIE_REUSE_GRACE))) {
            throw reuseOf(token, now);
        }
        if (!now.isBefore(token.getExpiresAt())) {
            throw sessionExpired("the refresh token presented has expired");
        }
        UserSummary account = users.findForSessionRenewal(token.getUserId())
                .orElseThrow(() -> sessionExpired("account " + token.getUserId() + " may no longer hold a session"));

        locks.lock(REFRESH_LOCK_SCOPE, token.getUserId());
        if (tokens.markUsedIfUnused(token.getId(), now) == 0
                && tokens.revokeFamily(token.getTokenFamilyId(), now) == 0) {
            throw reuseOf(token, now);
        }
        return issueSession(account, token.getTokenFamilyId(), successorWindowOf(token), now);
    }

    /**
     * Revokes the family of a refresh token presented after it was retired, and answers the MSG44
     * refusal to raise. Covers both a replay of an old token and the losers of concurrent refreshes of
     * one token, which are indistinguishable from a stolen copy raced against its owner.
     *
     * <p>Rule: TECHNICAL_DESIGN 7.15.
     *
     * <p>Reference: Lodderstedt, T. et al. (2025). <i>RFC 9700: Best Current Practice for OAuth 2.0
     * Security</i>, section 4.14 (refresh token rotation and reuse detection). IETF.
     */
    private BusinessException reuseOf(UserToken token, Instant now) {
        int revoked = familyRevoker.revoke(token.getUserId(), token.getTokenFamilyId(), now);
        log.warn(
                "Refresh token reuse detected for account {}: revoked {} tokens of family {}",
                token.getUserId(),
                revoked,
                token.getTokenFamilyId());
        return sessionExpired("a retired refresh token was presented again");
    }

    /**
     * Ends a session (SRS UC-05, section 3.2.3).
     *
     * <p>Revokes the presented refresh token and every other token of its family, so that no value
     * from this sign-in can open a new session. Logging out of one device therefore ends that device's
     * session and no other, because each sign-in starts a family of its own.
     *
     * <p><strong>The access token dies with the session.</strong> It names its session in the
     * {@code sid} claim, and once the family holds no unused refresh token the resource server refuses
     * it on the next request rather than at its expiry (D-33, {@link LiveSessions}). Only a token
     * issued before the claim existed outlives the session, for at most the fifteen minutes it had.
     *
     * <p>Answers the same whether the token was valid, already used, or never existed. A logout that
     * reported "that token was not valid" would be a way to test refresh tokens, and the caller has
     * nothing to do differently either way — the session is over.
     *
     * <p>When the mobile application names its messaging token, that installation stops receiving push
     * notifications in the same transaction (SRS 3.2.5). The account is the one the refresh token
     * belongs to, never one the request names, so a sign-out can silence only its own account's
     * device; a token the account does not hold is ignored as silently as an unknown refresh token.
     */
    @Transactional
    public void logout(String presentedToken, String fcmToken) {
        Instant now = clock.instant();
        tokens.findByTokenHashAndTokenType(tokenFactory.digestOf(presentedToken), TokenType.REFRESH)
                .ifPresent(token -> {
                    int revoked = familyRevoker.revoke(token.getUserId(), token.getTokenFamilyId(), now);
                    log.info("Closed a session for account {}: revoked {} tokens", token.getUserId(), revoked);
                    if (fcmToken != null && !fcmToken.isBlank()) {
                        users.deactivateDevice(token.getUserId(), fcmToken);
                    }
                });
    }

    // ------------------------------------------------------------------- UC-04

    /**
     * Creates a password reset link and announces it, for the address on SCR-05 (SRS UC-04, section
     * 3.2.4).
     *
     * <p>Answers nothing, and that is the whole design of it. SRS 3.2.4 says the system "always shows
     * MSG12", so an address nobody registered, an address whose account has never verified itself and
     * an address that is about to receive a link are three situations this method cannot be used to
     * tell apart. It returns {@code void} rather than a flag for that reason: there is no result for
     * a caller to leak.
     *
     * <p>Only a verified account gets a link, which SRS 3.2.4 states. An unverified address has not
     * been shown to belong to the person asking, so mailing a password-setting link to it would let
     * anyone who registered somebody else's address later take the account.
     *
     * <p>Status is not checked. A locked or banned account may hold a reset link and may spend it,
     * and still cannot sign in (BR-06). Refusing here would make the response depend on the account's
     * state, which is the question MSG12 exists to refuse.
     *
     * <p>What is identical is the <em>answer</em>, not the time it takes to give it: an address that
     * gets a link costs an update, an insert and an event that an unknown one does not, so the three
     * cases are still distinguishable by how long the request runs. {@link #login} equalises exactly
     * this, with a bcrypt verification against a hash of nothing, so the standard is the one this
     * class already sets elsewhere and this path does not meet. Recorded as A-29 rather than fixed
     * here, because the honest fix is not a sleep - a constant delay is a new guess at a number and
     * leaks under statistics anyway - but moving the work off the request, which is the mail module's
     * seam and does not exist yet.
     *
     * <p>The previous unused links are invalidated first. BR-04 makes each link single-use but says
     * nothing about a second request, and without this every request would leave another working link
     * behind in a mailbox - the same failure SRS 3.2.2 names for verification links, with a worse
     * consequence, so the same treatment.
     */
    @Transactional
    public void requestPasswordReset(String email) {
        Optional<UserSummary> found = users.findByEmail(email);
        if (found.isEmpty() || !found.get().emailVerified()) {
            log.info("Password reset requested for an address that cannot receive one");
            return;
        }
        UserSummary account = found.get();
        Instant now = clock.instant();

        tokens.invalidateUnused(account.userId(), TokenType.PASSWORD_RESET, now);

        String rawToken = tokenFactory.newToken();
        Instant expiresAt = now.plus(PASSWORD_RESET_TOKEN_LIFETIME);
        tokens.save(UserToken.issue(
                account.userId(), TokenType.PASSWORD_RESET, tokenFactory.digestOf(rawToken), expiresAt));
        events.publishEvent(new PasswordResetTokenIssued(account.userId(), account.email(), rawToken, expiresAt));
        log.info("Issued a password reset link for account {}", account.userId());
    }

    /**
     * Spends a reset link and sets the new password, ending every session of the account (SRS UC-04,
     * BR-04).
     *
     * <p>Three writes in one transaction, and the transaction is the point. The link is marked used,
     * the hash is replaced and every refresh token of the account is revoked; a crash between the
     * second and the third would leave the old password gone and the old sessions alive, which is
     * exactly the outcome BR-04's second sentence exists to prevent.
     *
     * <p>The password is checked before any of it. BR-02 is applied by {@link PasswordPolicy} rather
     * than only by the request record, so that a new entry point cannot forget it, and it runs first
     * so a request that was never going to succeed spends no link.
     *
     * <p>The lookup is by digest <em>and</em> kind, so a verification link cannot set a password.
     * Unknown, already used and expired all answer MSG07 and are indistinguishable on purpose. The
     * entity decides "used" and "expired"; this method supplies the instant.
     *
     * <p>Every refresh token is revoked, not one family: BR-04 says "all refresh tokens of the
     * account", and somebody resetting a password is frequently doing it because another session is
     * one they did not open. {@code invalidateUnused} over {@code REFRESH} is that bulk write -
     * revocation and expiry are the same column, which is what makes one statement enough.
     *
     * @throws BusinessException {@code PASSWORD_POLICY_VIOLATION} (MSG03) or
     *     {@code TOKEN_INVALID_OR_EXPIRED} (MSG07)
     */
    @Transactional
    public void resetPassword(String presentedToken, String rawPassword) {
        PasswordPolicy.requireCompliant(rawPassword);
        Instant now = clock.instant();

        UserToken token = tokens.findByTokenHashAndTokenType(
                        tokenFactory.digestOf(presentedToken), TokenType.PASSWORD_RESET)
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.TOKEN_INVALID_OR_EXPIRED, "no password reset token matches the presented value"));

        token.markUsed(now);
        tokens.save(token);
        users.changePassword(token.getUserId(), passwordEncoder.encode(rawPassword));
        int revoked = tokens.invalidateUnused(token.getUserId(), TokenType.REFRESH, now);
        liveSessions.evictAccountAfterCommit(token.getUserId());
        log.info("Reset the password of account {}: revoked {} sessions", token.getUserId(), revoked);
    }

    /**
     * Writes the refresh token and builds the pair the caller receives.
     *
     * <p>Transactional at the caller's level rather than here: {@link #refresh} has to retire the old
     * token and insert the new one together, or a crash between the two would leave a client holding a
     * value that has been spent and no replacement.
     */
    private IssuedSession issueSession(UserSummary account, UUID family, Duration refreshWindow, Instant now) {
        String refreshToken = tokenFactory.newToken();
        Instant refreshExpiresAt = now.plus(refreshWindow);
        tokens.save(UserToken.issueRefresh(
                account.userId(), tokenFactory.digestOf(refreshToken), refreshExpiresAt, family));

        AccessTokenIssuer.IssuedAccessToken access =
                accessTokens.issueFor(account.userId(), account.role().name(), family);
        boolean remembered = refreshWindow.compareTo(tokenProperties.refreshTokenTtl()) > 0;
        return new IssuedSession(
                access.value(),
                access.expiresAt(),
                refreshToken,
                refreshExpiresAt,
                account.role(),
                account.userId(),
                remembered);
    }

    /**
     * The window the successor of this token gets: thirty days when the sign-in asked to be
     * remembered, seven otherwise (SRS 3.2.3).
     *
     * <p>Read from the retired token's own window rather than from a stored flag, because there is no
     * column for one and because the window already records the answer. It is compared against the
     * ordinary window rather than measured, so that the microseconds between the two clock reads that
     * produced the original row cannot make a remembered session decay into an ordinary one after
     * enough rotations.
     */
    private Duration successorWindowOf(UserToken token) {
        Duration issuedFor = Duration.between(token.getCreatedAt(), token.getExpiresAt());
        return tokenProperties.refreshTokenTtl(issuedFor.compareTo(tokenProperties.refreshTokenTtl()) > 0);
    }

    /**
     * MSG44, for every way a session can turn out to be over.
     *
     * <p>The reason goes to the log and never into the response. Unknown, retired, expired and
     * "the account may no longer sign in" are four different facts about the value presented, and a
     * problem detail carries a sentence as well as a message code — four sentences would tell whoever
     * is holding a copied token exactly how far they got, which is the one thing the shared code
     * MSG44 exists to refuse. Every one of them answers the identical body.
     */
    private static BusinessException sessionExpired(String reason) {
        log.info("Session refused: {}", reason);
        return new BusinessException(ErrorCode.SESSION_EXPIRED, SESSION_OVER_DETAIL);
    }

    /**
     * Writes the token and announces the link. The event is published inside the transaction and
     * delivered after it commits, so nothing is mailed for a registration that rolled back.
     */
    private void issueVerificationToken(UserSummary account) {
        String rawToken = tokenFactory.newToken();
        Instant expiresAt = clock.instant().plus(VERIFICATION_TOKEN_LIFETIME);
        tokens.save(UserToken.issue(
                account.userId(), TokenType.EMAIL_VERIFICATION, tokenFactory.digestOf(rawToken), expiresAt));
        events.publishEvent(new VerificationTokenIssued(account.userId(), account.email(), rawToken, expiresAt));
    }
}
