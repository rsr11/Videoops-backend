package videoops_api.quota;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnWebApplication(type=ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name={"videoops.auth.enabled","videoops.quota.enabled"},havingValue="true")
public class DatabaseRateLimiter {
    private final JdbcTemplate jdbc;
    public DatabaseRateLimiter(JdbcTemplate jdbc){this.jdbc=jdbc;}
    // One atomic statement, using database time across API replicas.
    public boolean allow(String scope,String subject,int limit){
        if(limit<1) throw new IllegalArgumentException("Rate limit must be positive");
        return !jdbc.query("""
            INSERT INTO videoops_rate_windows(scope,subject,window_start,hits)
            VALUES (?,?,floor(extract(epoch FROM clock_timestamp())/60)::bigint,1)
            ON CONFLICT(scope,subject,window_start) DO UPDATE SET hits=videoops_rate_windows.hits+1
            WHERE videoops_rate_windows.hits<? RETURNING hits
            """,(rs,n)->rs.getInt(1),scope,subject,limit).isEmpty();
    }
}
