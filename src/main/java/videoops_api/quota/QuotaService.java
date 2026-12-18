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
import java.time.LocalDate;
import java.util.UUID;

@Service
@ConditionalOnWebApplication(type=ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name={"videoops.auth.enabled","videoops.ownership.enabled","videoops.quota.enabled"},havingValue="true")
public class QuotaService {
    private final JdbcTemplate jdbc;
    private final long dailyJobs, monthlyJobs, activeJobs, dailyUploads, dailyBytes;
    public QuotaService(JdbcTemplate jdbc,
            @Value("${videoops.quota.daily-jobs:10}") long dailyJobs,
            @Value("${videoops.quota.monthly-jobs:100}") long monthlyJobs,
            @Value("${videoops.quota.active-jobs:3}") long activeJobs,
            @Value("${videoops.quota.daily-uploads:10}") long dailyUploads,
            @Value("${videoops.quota.daily-upload-bytes:524288000}") long dailyBytes) {
        if (dailyJobs<1 || monthlyJobs<1 || activeJobs<1 || dailyUploads<1 || dailyBytes<1)
            throw new IllegalArgumentException("Quota limits must be positive");
        this.jdbc=jdbc; this.dailyJobs=dailyJobs; this.monthlyJobs=monthlyJobs;
        this.activeJobs=activeJobs; this.dailyUploads=dailyUploads; this.dailyBytes=dailyBytes;
    }
    // Mandatory: counters must roll back with the caller's upload registration or job+outbox.
    @Transactional(propagation=Propagation.MANDATORY)
    public void reserveUpload(UUID owner,long size) {
        lockOwner(owner);
        LocalDate day=today();
        Usage u=read(owner,day);
        if(size<1 || u.uploadsToday()>=dailyUploads || size>dailyBytes-u.reservedUploadBytesToday())
            throw exceeded("Daily upload quota exceeded");
        jdbc.update("""
            INSERT INTO videoops_daily_usage(owner_id,usage_day,uploads,upload_bytes) VALUES (?,?,1,?)
            ON CONFLICT(owner_id,usage_day) DO UPDATE SET
                uploads=videoops_daily_usage.uploads+1,
                upload_bytes=videoops_daily_usage.upload_bytes+EXCLUDED.upload_bytes
            """,owner,day,size);
    }
    @Transactional(propagation=Propagation.MANDATORY)
    public void reserveJob(UUID owner) {
        lockOwner(owner);
        LocalDate day=today();
        Usage u=read(owner,day);
        if(u.jobsToday()>=dailyJobs) throw exceeded("Daily job quota exceeded");
        if(u.jobsThisMonth()>=monthlyJobs) throw exceeded("Monthly job quota exceeded");
        if(u.activeJobs()>=activeJobs) throw exceeded("Active job quota exceeded");
        jdbc.update("""
            INSERT INTO videoops_daily_usage(owner_id,usage_day,jobs) VALUES (?,?,1)
            ON CONFLICT(owner_id,usage_day) DO UPDATE SET jobs=videoops_daily_usage.jobs+1
            """,owner,day);
    }
    private void lockOwner(UUID owner) {
        var ids=jdbc.query("SELECT id FROM videoops_users WHERE id=? FOR UPDATE",(rs,n)->rs.getObject(1,UUID.class),owner);
        if(ids.isEmpty()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Account unavailable");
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
        return new Usage(day,result[0],result[1],active,result[2],result[3],dailyJobs,monthlyJobs,activeJobs,dailyUploads,dailyBytes);
    }
    private static ResponseStatusException exceeded(String reason){return new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,reason);}
    public record Usage(LocalDate utcDay,long jobsToday,long jobsThisMonth,long activeJobs,long uploadsToday,
        long reservedUploadBytesToday,long dailyJobLimit,long monthlyJobLimit,long activeJobLimit,long dailyUploadLimit,long dailyUploadByteLimit){}
}
