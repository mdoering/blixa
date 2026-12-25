package org.catalogueoflife.editor.auth;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.function.Supplier;
import org.catalogueoflife.editor.user.AppUser;
import org.catalogueoflife.editor.user.AppUserMapper;
import org.catalogueoflife.editor.user.UserState;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authorization.AuthenticatedAuthorizationManager;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationDeniedException;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.authorization.AuthorizationResult;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.access.AccessDeniedHandlerImpl;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

// The default access rule: signed in AND the account is ACTIVE. SecurityConfig applies it to every
// request it doesn't list as an exception, so a new endpoint is closed to PENDING/DISABLED accounts
// without anyone having to think of it. As part of authorizeHttpRequests it sees the path the way
// Spring MVC routes it; comparing request URIs by hand let /%61pi/projects through.
class ActiveAccount implements AuthorizationManager<RequestAuthorizationContext> {

  private final AuthorizationManager<RequestAuthorizationContext> authenticated =
      AuthenticatedAuthorizationManager.authenticated();
  private final AppUserMapper users;

  ActiveAccount(AppUserMapper users) {
    this.users = users;
  }

  @Override
  public AuthorizationResult authorize(Supplier<? extends Authentication> authentication,
      RequestAuthorizationContext context) {
    AuthorizationResult signedIn = authenticated.authorize(authentication, context);
    if (signedIn == null || !signedIn.isGranted()) {
      return signedIn;
    }
    AppUser u = users.findByUsernameOrOrcid(authentication.get().getName());
    String state = u == null ? null : u.getState();
    return UserState.ACTIVE.name().equals(state) ? new AuthorizationDecision(true) : new Inactive(state);
  }

  // state is null if the account no longer exists.
  private static class Inactive extends AuthorizationDecision {
    private final String state;

    Inactive(String state) {
      super(false);
      this.state = state;
    }
  }

  // Tells an inactive account why it got a 403. A session whose account is gone gets the same 401 as
  // no session, which sends the frontend to the sign-in page. Any other denial (e.g. a missing CSRF
  // token) keeps Spring's default answer.
  static class DeniedHandler implements AccessDeniedHandler {
    private final AccessDeniedHandler other = new AccessDeniedHandlerImpl();

    @Override
    public void handle(HttpServletRequest req, HttpServletResponse res, AccessDeniedException e)
        throws IOException, ServletException {
      if (e instanceof AuthorizationDeniedException denied
          && denied.getAuthorizationResult() instanceof Inactive inactive) {
        if (inactive.state == null) {
          res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
          return;
        }
        res.setStatus(HttpServletResponse.SC_FORBIDDEN);
        res.setContentType("application/json");
        res.getWriter()
            .write("{\"error\":\"account not active\",\"state\":\"" + inactive.state + "\"}");
      } else {
        other.handle(req, res, e);
      }
    }
  }
}
