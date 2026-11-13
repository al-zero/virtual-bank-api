package com.vbank.config;

import com.vbank.auth.JwtAuthFilter;
import com.vbank.auth.JwtService;
import com.vbank.common.RateLimitFilter;
import jakarta.servlet.DispatcherType;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
public class SecurityConfig {

    // The filters are created here with `new` (not as @Component beans) so Spring Boot
    // does not also register them as plain servlet filters and run them twice.
    @Bean
    SecurityFilterChain filterChain(HttpSecurity http, JwtService jwtService, AppProperties props, Clock clock)
            throws Exception {
        http.csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a
                        // Let Spring's internal error dispatch through, otherwise real errors show up as 401
                        .dispatcherTypeMatchers(DispatcherType.ERROR, DispatcherType.FORWARD).permitAll()
                        .requestMatchers("/error", "/api/v1/auth/**", "/v3/api-docs/**", "/swagger-ui/**",
                                "/swagger-ui.html", "/actuator/health").permitAll()
                        // Payment providers: webhooks (signature-checked) and the browser redirect after approval.
                        .requestMatchers("/api/v1/webhooks/**", "/api/v1/topups/return/**", "/api/v1/topups/cancel/**")
                        .permitAll()
                        .anyRequest().authenticated())
                .exceptionHandling(e -> e.authenticationEntryPoint((req, res, ex) -> {
                    res.setStatus(401);
                    res.setContentType(MediaType.APPLICATION_JSON_VALUE);
                    res.getWriter().write("{\"code\":\"UNAUTHORIZED\",\"message\":\"Authentication required\"}");
                }))
                .addFilterBefore(new RateLimitFilter(props.rateLimit().authRequestsPerMinute(), clock),
                        UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(new JwtAuthFilter(jwtService), UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}

//package com.vbank.config;
//
//import com.vbank.auth.JwtAuthFilter;
//import com.vbank.auth.JwtService;
//import com.vbank.common.RateLimitFilter;
//import java.time.Clock;
//import org.springframework.context.annotation.Bean;
//import org.springframework.context.annotation.Configuration;
//import org.springframework.http.MediaType;
//import org.springframework.security.config.annotation.web.builders.HttpSecurity;
//import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;

//import org.springframework.security.config.http.SessionCreationPolicy;
//import org.springframework.security.web.SecurityFilterChain;
//import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
//
//@Configuration
//public class SecurityConfig {
//
//    // The filters are created here with `new` (not as @Component beans) so Spring Boot
//    // does not also register them as plain servlet filters and run them twice.
//    @Bean
//    SecurityFilterChain filterChain(HttpSecurity http, JwtService jwtService, AppProperties props, Clock clock)
//            throws Exception {
//        http.csrf(AbstractHttpConfigurer::disable)
//                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
//                .authorizeHttpRequests(a -> a
//                        .requestMatchers("/api/v1/auth/**", "/v3/api-docs/**", "/swagger-ui/**",
//                                "/swagger-ui.html", "/actuator/health").permitAll()
//                        .anyRequest().authenticated())
//                .exceptionHandling(e -> e.authenticationEntryPoint((req, res, ex) -> {
//                    res.setStatus(401);
//                    res.setContentType(MediaType.APPLICATION_JSON_VALUE);
//                    res.getWriter().write("{\"code\":\"UNAUTHORIZED\",\"message\":\"Authentication required\"}");
//                }))
//                .addFilterBefore(new RateLimitFilter(props.rateLimit().authRequestsPerMinute(), clock),
//                        UsernamePasswordAuthenticationFilter.class)
//                .addFilterBefore(new JwtAuthFilter(jwtService), UsernamePasswordAuthenticationFilter.class);
//        return http.build();
//    }
//}
