package videoops_api.quota;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.DataAccessException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;

// Constructed inside SecurityFilterChain, not a servlet filter bean (avoids duplicate registration).
public class QuotaRateFilter extends OncePerRequestFilter {
    private final DatabaseRateLimiter limiter;
    private final int login,register,workspace,google,session;
    public QuotaRateFilter(DatabaseRateLimiter limiter,int login,int register,int workspace){
        this(limiter,login,register,workspace,10);
    }
    public QuotaRateFilter(DatabaseRateLimiter limiter,int login,int register,int workspace,int google){
        this(limiter,login,register,workspace,google,30);
    }
    public QuotaRateFilter(DatabaseRateLimiter limiter,int login,int register,int workspace,int google,int session){
        if(login<1 || register<1 || workspace<1 || google<1 || session<1) throw new IllegalArgumentException("Rate limits must be positive");
        this.limiter=limiter;this.login=login;this.register=register;this.workspace=workspace;this.google=google;this.session=session;
    }
    @Override protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain)
            throws ServletException,IOException {
        String path=org.springframework.web.util.UrlPathHelper.defaultInstance.getPathWithinApplication(req);
        String scope=null,subject=null; int limit=0;
        if("POST".equals(req.getMethod()) && path.equals("/api/v1/auth/login")){
            scope="login";subject=req.getRemoteAddr();limit=login;
        }else if("POST".equals(req.getMethod()) && path.equals("/api/v1/auth/register")){
            scope="register";subject=req.getRemoteAddr();limit=register;
        }else if("POST".equals(req.getMethod()) && (path.equals("/api/v1/auth/google") || path.equals("/api/v1/auth/google/challenge"))){
            scope="google";subject=req.getRemoteAddr();limit=google;
        }else if("POST".equals(req.getMethod()) && (path.equals("/api/v1/auth/refresh") || path.equals("/api/v1/auth/logout")
                || path.equals("/api/v1/auth/logout-all"))){
            scope="session";subject=req.getRemoteAddr();limit=session;
        }else if(path.startsWith("/api/v1/workspace/")){
            var auth=SecurityContextHolder.getContext().getAuthentication();
            if(auth!=null && auth.isAuthenticated() && auth.getPrincipal() instanceof Jwt jwt){
                scope="workspace";subject=jwt.getSubject();limit=workspace;
            }
        }
        if(scope!=null){
            boolean allowed;
            try{allowed=limiter.allow(scope,subject,limit);}
            catch(DataAccessException e){reject(res,503,"RATE_LIMIT_UNAVAILABLE");return;}
            if(!allowed){res.setHeader("Retry-After","60");reject(res,429,"RATE_LIMIT_EXCEEDED");return;}
        }
        chain.doFilter(req,res);
    }
    private void reject(HttpServletResponse res,int status,String code)throws IOException{
        res.setStatus(status);res.setContentType("application/json");res.setHeader("Cache-Control","no-store");
        res.getWriter().write("{\"code\":\""+code+"\"}");
    }
}