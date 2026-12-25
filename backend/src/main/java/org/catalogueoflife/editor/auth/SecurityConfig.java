package org.catalogueoflife.editor.auth;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.savedrequest.NullRequestCache;

@Configuration
public class SecurityConfig {

  @Bean
  PasswordEncoder passwordEncoder() {
    return new BCryptPasswordEncoder();
  }

  @Bean
  SecurityFilterChain filterChain(HttpSecurity http,
                                  org.catalogueoflife.editor.user.OrcidUserService orcidUserService,
                                  org.catalogueoflife.editor.user.AppUserMapper appUserMapper,
                                  ClientRegistrationRepository clientRegistrations) throws Exception {
    http
        .authorizeHttpRequests(auth -> auth
            .requestMatchers("/api/ping").permitAll()
            .requestMatchers("/api/auth/login", "/login/**", "/oauth2/**").permitAll()
            .requestMatchers("/api/public/**", "/api/config").permitAll()
            // Public reference-PDF download (name/PdfController) -- hosted PDFs must be citable
            // without auth, same as GET /pdf/{filename} itself is a public read, unlike the
            // authenticated POST/DELETE .../references/{id}/pdf under /api/**.
            .requestMatchers("/pdf/**").permitAll()
            // What a PENDING or DISABLED account may still do: load the SPA's "awaiting approval"
            // screen, submit its access request, and accept a project invitation (which activates a
            // PENDING account; InvitationService rejects DISABLED ones itself). Logging out is handled
            // before these rules. /error is where the container renders a failed request.
            .requestMatchers("/api/me", "/api/me/application", "/api/invitations/**", "/error")
            .authenticated()
            .anyRequest().access(new ActiveAccount(appUserMapper)))
        .csrf(csrf -> csrf
            .csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
            .csrfTokenRequestHandler(new SpaCsrfTokenRequestHandler())
            // /api/public/** is unauthenticated (permitAll above) -- there's no session cookie for
            // a CSRF token to protect, so a visitor's browser can never have picked one up before
            // e.g. POSTing a join request from a public project page. Exempt the whole permitAll
            // public surface, same reasoning as the existing "no session, no CSRF" exemptions.
            .ignoringRequestMatchers("/api/public/**"))
        .addFilterAfter(new CsrfCookieFilter(),
            org.springframework.security.web.authentication.www.BasicAuthenticationFilter.class)
        .formLogin(form -> form
            .loginProcessingUrl("/api/auth/login")
            .successHandler((req, res, a) -> res.setStatus(HttpStatus.OK.value()))
            .failureHandler((req, res, e) -> res.setStatus(HttpStatus.UNAUTHORIZED.value())))
        // Requests that need a login come from the SPA, which finds its own way back. Remembering them
        // would give every anonymous request a session.
        .requestCache(cache -> cache.requestCache(new NullRequestCache()))
        // After an ORCID login always land on the SPA root, NOT the saved request. Without this the
        // default SavedRequestAwareAuthenticationSuccessHandler replays whatever request triggered
        // auth -- typically the SPA's own unauthenticated GET /api/me (which the ExceptionTranslation
        // filter still saves before the 401 entry point), sending the user to `/api/me?continue`
        // (raw JSON) instead of the app. alwaysUse=true ignores the saved request.
        // prompt=login pass-through: after an explicit sign-out the SPA asks ORCID to re-authenticate
        // (see PromptLoginAuthorizationRequestResolver).
        .oauth2Login(o -> o
            .authorizationEndpoint(a -> a.authorizationRequestResolver(
                new PromptLoginAuthorizationRequestResolver(clientRegistrations)))
            .userInfoEndpoint(u -> u.oidcUserService(orcidUserService))
            .defaultSuccessUrl("/projects", true))
        .logout(out -> out.logoutUrl("/api/auth/logout")
            .logoutSuccessHandler((req, res, a) -> res.setStatus(HttpStatus.OK.value())))
        .exceptionHandling(ex -> ex
            .accessDeniedHandler(new ActiveAccount.DeniedHandler())
            .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)));
    return http.build();
  }
}
