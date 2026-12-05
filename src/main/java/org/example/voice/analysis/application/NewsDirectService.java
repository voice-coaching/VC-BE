package org.example.voice.analysis.application;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.example.voice.analysis.infrastructure.runpod.RunPodContractException;
import org.example.voice.coaching.domain.port.CoachingUsageReservation;
import org.example.voice.practicecontent.domain.type.LearningFocus;
import org.example.voice.training.domain.port.RecordingMediaPreparationStore;
import org.example.voice.training.domain.port.TrainingSessionWriter;
import org.example.voice.training.domain.model.SentenceTranscript;
import org.example.voice.training.infrastructure.TrainingSessionJpaRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
@RequiredArgsConstructor
public class NewsDirectService {
    private final JdbcTemplate jdbc;
    private final TrainingSessionJpaRepository sessions;
    private final TrainingSessionWriter completion;
    private final RecordingMediaPreparationStore media;
    private final CoachingUsageReservation usage;
    private final AnalysisCapabilitiesService capabilities;
    private final ObjectMapper mapper;
    private final SecureRandom random = new SecureRandom();

    @Value("${analysis.news-direct.enabled:false}")
    private boolean enabled;

    public record Grant(UUID attemptId, String historyClaim, long analysisId, long recordingId,
                        String audioSha256, String scriptSha256, UUID jobId, String state) {}
    public record Status(UUID attemptId, UUID jobId, long analysisId, long recordingId, String state, JsonNode result) {}
    public record Poll(UUID attemptId, long sessionId, boolean expired) {}

    @Transactional
    public Grant reserve(long user, long sessionId, long recording, boolean accepted, String revision) {
        var session = sessions.findByIdForUpdate(sessionId)
                .filter(s -> Long.valueOf(user).equals(s.getUserId()))
                .orElseThrow(() -> problem(404, "NEWS_SESSION_NOT_FOUND"));
        var existing = jdbc.query("""
                SELECT n.attempt_id,n.history_claim,n.analysis_id,n.recording_id,n.audio_sha256,n.script_sha256,n.job_id,n.state
                FROM news_direct_attempts n JOIN training_sessions s ON s.id=n.session_id
                JOIN voice_recordings r ON r.id=n.recording_id AND r.training_session_id=s.id
                WHERE n.session_id=? AND n.owner_id=? AND s.user_id=n.owner_id AND s.content_id=n.content_id
                AND s.sentence_index=n.sentence_index AND s.status<>'CANCELED' AND r.is_selected AND r.deleted_at IS NULL
                """, (r,i) -> new Grant(r.getObject(1, UUID.class),r.getString(2),r.getLong(3),
                r.getLong(4),r.getString(5),r.getString(6),r.getObject(7,UUID.class),r.getString(8)), sessionId,user);
        if (!existing.isEmpty()) {
            if (existing.getFirst().recordingId() != recording) throw problem(409, "NEWS_RECORDING_CHANGED");
            return existing.getFirst();
        }
        if (!enabled) throw problem(503, "NEWS_DIRECT_UNAVAILABLE");
        var policy = capabilities.getCapabilities();
        if (!"CONFIGURED".equals(policy.recordingUpload().name())) throw problem(503,"NEWS_DIRECT_UNAVAILABLE");
        if (policy.voiceProcessingConsentRequired() && (!accepted || revision == null ||
                !revision.equals(policy.consentPolicyRevision()))) throw problem(409, "NEWS_CONSENT_REQUIRED");
        if (session.getContent() == null || session.getContent().getContentType() == null
                || session.getSentenceIndex() == null
                || session.getContent().getLearningFocus() == LearningFocus.INTONATION
                || (session.getCourseStepId() != null && session.getCourseEducationRevisionId() == null)
                || session.getLearningFocus() != LearningFocus.PRONUNCIATION
                || !List.of("RECORDING","UPLOADING").contains(session.getStatus().name()))
            throw problem(409, "NEWS_SESSION_INELIGIBLE");
        var durations = jdbc.query("""
                SELECT r.duration_ms FROM voice_recordings r WHERE r.id=? AND r.training_session_id=?
                AND r.is_selected AND r.deleted_at IS NULL AND r.quality_status='PASS'
                AND NOT EXISTS (SELECT 1 FROM title_exams WHERE training_session_id=?)
                FOR UPDATE OF r
                """,(r,i) -> r.getInt(1),recording,sessionId,sessionId);
        if (durations.isEmpty()) throw problem(409, "NEWS_RECORDING_UNAVAILABLE");
        var receipt = media.find(recording).orElseThrow(() -> problem(409,"NEWS_RECORDING_UNAVAILABLE"));
        if (receipt.canonicalVideoSha256() != null) throw problem(422,"NEWS_AUDIO_REQUIRED");
        var attempt = UUID.randomUUID();
        // All admission paths lock the session before checking the selected recording.
        var analysis = jdbc.query("""
                INSERT INTO analysis_results(recording_id,status,created_at,active_request_event_id,analysis_profile)
                SELECT ?,'PENDING',now(),?,'NEWS_DIRECT_V1'
                WHERE NOT EXISTS (SELECT 1 FROM analysis_results WHERE recording_id=?)
                RETURNING id
                """,(r,i) -> r.getLong(1),recording,attempt.toString(),recording);
        if (analysis.isEmpty()) throw problem(409, "NEWS_RECORDING_ALREADY_SUBMITTED");
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String claim = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String script = session.analysisScriptText();
        if (script.isBlank() || script.codePointCount(0,script.length()) > 300
                || durations.getFirst() <= 0 || durations.getFirst() > 90_000)
            throw problem(422,"NEWS_INPUT_LIMIT");
        String scriptHash = session.getSentenceTextSha256();
        if (!SentenceTranscript.sha256(script).equals(scriptHash))
            throw problem(409,"NEWS_SCRIPT_CHANGED");
        jdbc.update("""
                INSERT INTO news_direct_attempts(attempt_id,session_id,recording_id,analysis_id,history_claim,
                    script_sha256,audio_sha256,owner_id,content_id,sentence_index) VALUES (?,?,?,?,?,?,?,?,?,?)
                """,attempt,sessionId,recording,analysis.getFirst(),claim,scriptHash,receipt.sourceSha256(),
                user,session.getContent().getId(),session.getSentenceIndex());
        usage.reserve(user,analysis.getFirst(),recording,attempt,script,durations.getFirst());
        session.startAnalysis();
        return new Grant(attempt,claim,analysis.getFirst(),recording,receipt.sourceSha256(),scriptHash,null,"PENDING");
    }

    @Transactional(readOnly=true)
    public Status status(long user, long session) {
        return jdbc.query("""
                SELECT n.attempt_id,n.job_id,n.analysis_id,n.recording_id,n.state,n.result_json::text
                FROM news_direct_attempts n JOIN training_sessions s ON s.id=n.session_id
                JOIN voice_recordings r ON r.id=n.recording_id AND r.training_session_id=s.id
                WHERE s.user_id=? AND s.id=? AND n.owner_id=s.user_id AND n.content_id=s.content_id
                AND n.sentence_index=s.sentence_index AND r.is_selected AND r.deleted_at IS NULL
                """,(r,i) -> new Status(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getLong(3),
                r.getLong(4),r.getString(5),r.getString(6)==null?null:mapper.readTree(r.getString(6))),
                user,session).stream().findFirst().orElseThrow(() -> problem(404,"NEWS_RESULT_NOT_FOUND"));
    }

    // The authenticated producer and the collector use the same session lock and completion transaction.
    @Transactional
    public boolean receiveIfReserved(UUID attempt, UUID job, UUID execution, String claimHash, Long content, JsonNode result) {
        var matches = jdbc.query("SELECT session_id FROM news_direct_attempts WHERE attempt_id=?",
                (r,i) -> r.getLong(1), attempt);
        if (matches.isEmpty()) return false;
        long session = matches.getFirst();
        if (sessions.findByIdForUpdate(session).isEmpty()) throw problem(409,"NEWS_SESSION_CHANGED");
        var row = jdbc.queryForMap("""
                SELECT history_claim,content_id,script_sha256,audio_sha256,state,job_id,
                    result_json=CAST(? AS jsonb) AS same_result
                FROM news_direct_attempts WHERE attempt_id=? FOR UPDATE
                """, result.toString(), attempt);
        var identity = result.path("sourceIdentity");
        if (!SentenceTranscript.sha256((String)row.get("history_claim")).equals(claimHash)
                || !Objects.equals(content,row.get("content_id"))
                || !row.get("audio_sha256").equals(identity.path("audioSha256").asText())
                || !row.get("script_sha256").equals(identity.path("scriptSha256").asText())
                || (row.get("job_id") != null && !job.equals(row.get("job_id"))))
            throw problem(409,"NEWS_RESULT_IDENTITY_MISMATCH");
        if (!"PENDING".equals(row.get("state"))) {
            if (!job.equals(row.get("job_id")) || !Boolean.TRUE.equals(row.get("same_result")))
                throw problem(409,"NEWS_RESULT_CHANGED");
            return true;
        }
        var view = mapper.createObjectNode();
        view.put("schemaVersion","voice-coaching.direct-analysis.v1").put("status","RESULT_READY")
                .put("clientAttemptId",attempt.toString()).put("jobId",job.toString()).put("executionId",execution.toString());
        view.set("result", result);
        settle(new Poll(attempt,session,false), view);
        return true;
    }

    // The lease lets another instance continue after a restart without holding a DB transaction over HTTP.
    @Transactional
    public List<Poll> due() {
        return jdbc.query("""
                WITH due AS (SELECT attempt_id FROM news_direct_attempts WHERE state='PENDING'
                    AND next_check_at<=now() ORDER BY next_check_at LIMIT 8 FOR UPDATE SKIP LOCKED)
                UPDATE news_direct_attempts n SET next_check_at=now()+interval '15 seconds'
                FROM due WHERE n.attempt_id=due.attempt_id
                RETURNING n.attempt_id,n.session_id,n.created_at < now()-interval '24 hours'
                """,(r,i) -> new Poll(r.getObject(1,UUID.class),r.getLong(2),r.getBoolean(3)));
    }

    @Transactional
    public void settle(Poll poll, JsonNode view) {
        var session = sessions.findByIdForUpdate(poll.sessionId()).orElse(null);
        if (session == null) return;
        var rows = jdbc.queryForList("""
                SELECT n.*,r.duration_ms,r.is_selected,r.deleted_at FROM news_direct_attempts n
                JOIN voice_recordings r ON r.id=n.recording_id AND r.training_session_id=n.session_id
                WHERE n.attempt_id=? AND n.session_id=? AND n.state='PENDING' FOR UPDATE OF n,r
                """, poll.attemptId(), poll.sessionId());
        if (rows.isEmpty()) return;
        var row = rows.getFirst();
        boolean current = Boolean.TRUE.equals(row.get("is_selected")) && row.get("deleted_at")==null
                && Objects.equals(session.getUserId(), row.get("owner_id")) && session.getContent()!=null
                && session.getContent().getId().equals(row.get("content_id"))
                && java.util.Objects.equals(session.getSentenceIndex(),row.get("sentence_index"))
                && row.get("script_sha256").equals(session.getSentenceTextSha256())
                && "ANALYZING".equals(session.getStatus().name());
        if (current && view == null && !poll.expired()) return;
        UUID job = null;
        BigDecimal score = null;
        String feedback = null;
        JsonNode result = null;
        if (current && view != null) {
            if (!"voice-coaching.direct-analysis.v1".equals(view.path("schemaVersion").asText())
                    || !poll.attemptId().toString().equals(view.path("clientAttemptId").asText()))
                throw problem(409, "NEWS_RESULT_IDENTITY_MISMATCH");
            String state = view.path("status").asText();
            job = UUID.fromString(view.path("jobId").asText());
            if (row.get("job_id") != null && !row.get("job_id").equals(job))
                throw problem(409,"NEWS_JOB_CHANGED");
            if ("QUEUED".equals(state) || "RUNNING".equals(state)) {
                jdbc.update("UPDATE news_direct_attempts SET job_id=? WHERE attempt_id=? AND job_id IS NULL",
                        job,poll.attemptId());
                return;
            }
            if ("RESULT_READY".equals(state)) {
                result = view.path("result");
                var identity = result.path("sourceIdentity");
                if (!UUID.fromString(view.path("executionId").asText()).toString().equals(identity.path("executionId").asText())
                        || !row.get("script_sha256").equals(identity.path("scriptSha256").asText())
                        || !row.get("audio_sha256").equals(identity.path("audioSha256").asText()))
                    throw problem(409,"NEWS_RESULT_IDENTITY_MISMATCH");
                if (result.path("failure").isNull() && "ACCEPT".equals(result.path("decision").path("status").asText())) {
                    var scoring = result.path("score");
                    var value = scoring.path("overallScore");
                    if (!"RUBRIC_COMPUTED".equals(scoring.path("validity").asText()) || !value.isNumber()
                            || value.decimalValue().signum()<0 || value.decimalValue().compareTo(BigDecimal.valueOf(100))>0)
                        throw problem(409,"NEWS_RESULT_SCORE_INVALID");
                    score = value.decimalValue();
                    feedback = result.path("coaching").path("feedback").asText(null);
                }
            } else if (!"FAILED".equals(state) && !"CANCELLED".equals(state)) {
                throw problem(409,"NEWS_RESULT_STATE_INVALID");
            }
        }
        boolean completed = current && score != null;
        String finalState = completed ? "COMPLETED" : "FAILED";
        long analysis = ((Number)row.get("analysis_id")).longValue();
        int changed = jdbc.update("""
                UPDATE analysis_results SET status=?,overall_score=?,summary_feedback=?,analyzed_at=now(),
                    coaching_delivered=?,analysis_outcome=?,failure_reason=?
                WHERE id=? AND active_request_event_id=? AND status='PENDING'
                """,finalState,score,feedback,completed,completed?"COACHING_READY":null,
                completed?null:"NEWS_DIRECT_UNAVAILABLE",analysis,poll.attemptId().toString());
        if (changed != 1 && current) throw problem(409,"NEWS_ANALYSIS_CHANGED");
        jdbc.update("""
                UPDATE news_direct_attempts SET state=?,job_id=COALESCE(?,job_id),result_json=CAST(? AS jsonb) WHERE attempt_id=?
                """,finalState,job,result==null?null:result.toString(),poll.attemptId());
        jdbc.update("""
                UPDATE coaching_usage_reservations SET state=? WHERE analysis_id=? AND request_event_id=? AND state='RESERVED'
                """,completed?"CONSUMED":"RELEASED",analysis,poll.attemptId());
        if (completed) {
            completion.complete(poll.sessionId(), Math.max(1,((Number)row.get("duration_ms")).intValue()/1000));
        } else if (current) {
            jdbc.update("UPDATE training_sessions SET status='FAILED',failure_reason=? WHERE id=? AND status='ANALYZING'",
                    "NEWS_DIRECT_UNAVAILABLE",poll.sessionId());
        }
    }

    private static RunPodContractException problem(int status,String code) {
        return new RunPodContractException(status,code);
    }
}
