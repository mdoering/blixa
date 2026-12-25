package org.catalogueoflife.editor.discussion;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

// A write or lock names a work objective that isn't an OPEN discussion of the project (any more),
// typically because someone resolved it meanwhile. ApiExceptionHandler adds CODE to the 400 body, so
// the frontend can tell it from other bad requests and stop sending the objective.
public class ObjectiveNotOpenException extends ResponseStatusException {

  public static final String CODE = "objective_not_open";

  public ObjectiveNotOpenException(int discussionId) {
    super(HttpStatus.BAD_REQUEST, "unknown or non-open objective (discussion): " + discussionId);
  }
}
