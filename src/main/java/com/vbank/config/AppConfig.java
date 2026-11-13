package com.vbank.config;

import com.vbank.auth.LoginAttemptPolicy;
import com.vbank.pin.PinAttemptPolicy;
import java.time.Clock;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

@Configuration
public class AppConfig {

    /** Injected so tests can move time forward instead of sleeping for 15 minutes. */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    LoginAttemptPolicy loginAttemptPolicy(AppProperties props) {
        return new LoginAttemptPolicy(props.lockout().maxAttempts(), Duration.ofMinutes(props.lockout().lockMinutes()));
    }

    @Bean
    PinAttemptPolicy pinAttemptPolicy(AppProperties props) {
        return new PinAttemptPolicy(props.pin().maxAttempts(), Duration.ofMinutes(props.pin().lockMinutes()));
    }
}
