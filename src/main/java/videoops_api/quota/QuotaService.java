package videoops_api.quota;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import videoops_api.api.ApiException;
import videoops_api.plan.Plan;
import videoops_api.plan.PlanCatalog;
import videoops_api.plan.PlanLimits;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Per-user limits (by plan), per-user upload limits, the site-wide daily conversion limit and the
 * pause switch. Every reservation runs inside the caller's transaction, so it rolls back together
 * with the upload registration or the job + outbox row.
 *
 * Errors carry a stable code (see ApiException): DAILY_JOBS, MONTHLY_JOBS, ACTIVE_JOBS,
 * DAILY_UPLOADS, UPLOAD_TOO_LARGE, SITE_BUSY (all 429 except UPLOAD_TOO_LARGE 400) and PAUSED (503).
 */
@Service
@ConditionalOnWebApplication(type=ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name={"videoops.auth.enabled","videoops.ownership.enabled","videoops.quota.enabled"},havingValue="true")
public class QuotaService {
    private final JdbcTemplate jdbc;
    private final PlanCatalog plans;
    private final long dailyUploads, dailyBytes, siteDailyJobs;
    public QuotaService(JdbcTemplate jdbc, PlanCatalog plans,
            @Value("${videoops.quota.daily-uploads:10}") long dailyUploads,
            @Value("${videoops.quota.daily-upload-bytes:524288000}") long dailyBytes,
            @Value("${videoops.site.daily-jobs:200}") long siteDailyJobs) {
        if (dailyUploads<1 || dailyBytes<1 || siteDailyJobs<1)
            throw new IllegalArgumentException("Quota limits must be positive");
        this.jdbc=jdbc; this.plans=plans;
        this.dailyUploads=dailyUploads; this.dailyBytes=dailyBytes; this.siteDailyJobs=siteDailyJobs;
    }
    // Mandatory: counters must roll back with the caller's upload registration or job+outbox.
    @Transactional(propagation=Propagation.MANDATORY)
    public void reserveUpload(UUID owner,long size) {
        requireNotPaused();
        PlanLimits limits=plans.limits(lockOwner(owner));
        if(size<1 || size>limits.maxUploadBytes())
            throw new ApiException(HttpStatus.BAD_REQUEST,"UPLOAD_TOO_LARGE","This file is larger than your plan allows");
        LocalDate day=today();
        Usage u=read(owner,day);
        if(u.uploadsToday()>=dailyUploads || size>dailyBytes-u.reservedUploadBytesToday())
            throw exceeded("DAILY_UPLOADS","Daily upload limit reached");
        jdbc.update("""
            INSERT INTO videoops_daily_usage(owner_id,usage_day,uploads,upload_bytes) VALUES (?,?,1,?)
            ON CONFLICT(owner_id,usage_day) DO UPDATE SET
                uploads=videoops_daily_usage.uploads+1,
                upload_bytes=videoops_daily_usage.upload_bytes+EXCLUDED.upload_bytes
            """,owner,day,size);
    }
    @Transactional(propagation=Propagation.MANDATORY)
    public void reserveJob(UUID owner) {
        requireNotPaused();
        PlanLimits limits=plans.limits(lockOwner(owner));
        LocalDate day=today();
        Usage u=read(owner,day);
        if(u.jobsToday()>=limits.dailyJobs()) throw exceeded("DAILY_JOBS","Daily conversion limit reached");
        if(u.jobsThisMonth()>=limits.monthlyJobs()) throw exceeded("MONTHLY_JOBS","Monthly conversion limit reached");
        if(u.activeJobs()>=limits.activeJobs()) throw exceeded("ACTIVE_JOBS","Too many conversions running at once");
        // Site-wide limit: the conditional upsert locks today's row, so concurrent requests are serialised.
        int reserved=jdbc.update("""
            INSERT INTO videoops_site_usage(usage_day,jobs) VALUES (?,1)
            ON CONFLICT(usage_day) DO UPDATE SET jobs=videoops_site_usage.jobs+1
            WHERE videoops_site_usage.jobs < ?
            """,day,siteDailyJobs);
        if(reserved!=1) throw exceeded("SITE_BUSY","VideoOps has reached today's conversion limit. Please try again tomorrow");
        jdbc.update("""
            INSERT INTO videoops_daily_usage(owner_id,usage_day,jobs) VALUES (?,?,1)
            ON CONFLICT(owner_id,usage_day) DO UPDATE SET jobs=videoops_daily_usage.jobs+1
            """,owner,day);
    }
    public boolean paused() {
        return Boolean.TRUE.equals(jdbc.query("SELECT paused FROM videoops_site_settings WHERE id",
            rs -> rs.next() ? rs.getBoolean(1) : Boolean.FALSE));
    }
    private void requireNotPaused() {
        if(paused()) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,"PAUSED",
            "New uploads and conversions are paused. Existing videos are still available");
    }
    private Plan lockOwner(UUID owner) {
        var rows=jdbc.query("SELECT plan FROM videoops_users WHERE id=? FOR UPDATE",(rs,n)->rs.getString(1),owner);
        if(rows.isEmpty()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Account unavailable");
        return Plan.fromStored(rows.getFirst());
    }
    private Plan plan(UUID owner) {
        var rows=jdbc.query("SELECT plan FROM videoops_users WHERE id=?",(rs,n)->rs.getString(1),owner);
        return Plan.fromStored(rows.isEmpty()?null:rows.getFirst());
    }
    private LocalDate today(){return jdbc.queryForObject("SELECT (clock_timestamp() AT TIME ZONE 'UTC')::date",LocalDate.class);}
    public Usage usage(UUID owner){return read(owner,today());}
    private Usage read(UUID owner,LocalDate day){
        var result=jdbc.queryForObject("""
            SELECT COALESCE(sum(jobs) FILTER (WHERE usage_day=?),0), COALESCE(sum(jobs),0),
                   COALESCE(sum(uploads) FILTER (WHERE usage_day=?),0),
                   COALESCE(sum(upload_bytes) FILTER (WHERE usage_day=?),0)
            FROM videoops_daily_usage WHERE owner_id=? AND usage_day>=? AND usage_day<=?
            """,(rs,n)->new long[]{rs.getLong(1),rs.getLong(2),rs.getLong(3),rs.getLong(4)},
            day,day,day,owner,day.withDayOfMonth(1),day);
        Long active=jdbc.queryForObject("SELECT count(*) FROM render_jobs WHERE owner_id=? AND status IN ('PENDING','PROCESSING')",Long.class,owner);
        Plan plan=plan(owner);
        PlanLimits l=plans.limits(plan);
        return new Usage(day,result[0],result[1],active,result[2],result[3],
            l.dailyJobs(),l.monthlyJobs(),l.activeJobs(),dailyUploads,dailyBytes,
            plan.name(),l.maxVideoSeconds(),l.maxUploadBytes(),l.retentionDays(),paused());
    }
    private static ApiException exceeded(String code,String message){return new ApiException(HttpStatus.TOO_MANY_REQUESTS,code,message);}
    // Existing fields unchanged; plan, maxVideoSeconds, maxUploadBytes, retentionDays and paused are new (A1/A6).
    public record Usage(LocalDate utcDay,long jobsToday,long jobsThisMonth,long activeJobs,long uploadsToday,
        long reservedUploadBytesToday,long dailyJobLimit,long monthlyJobLimit,long activeJobLimit,long dailyUploadLimit,long dailyUploadByteLimit,
        String plan,int maxVideoSeconds,long maxUploadBytes,int retentionDays,boolean paused){}
}