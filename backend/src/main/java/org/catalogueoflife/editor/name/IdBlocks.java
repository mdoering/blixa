package org.catalogueoflife.editor.name;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

// Reserves ids for bulk jobs. A counter's row stays locked until the transaction that raised it ends,
// so a long job taking its ids one by one would keep everyone else from adding records meanwhile. This
// reserves a block in a transaction of its own instead. If the job fails, its ids are left unused.
//
// Never mix with IdSeqMapper.allocate for the same project and entity in one transaction: that holds
// the lock this waits for.
@Component
public class IdBlocks {

  private final IdSeqMapper idSeq;

  public IdBlocks(IdSeqMapper idSeq) {
    this.idSeq = idSeq;
  }

  // Reserves `count` consecutive ids and returns the first.
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public int reserve(int projectId, String entity, int count) {
    return idSeq.allocateBlock(projectId, entity, count) - count + 1;
  }
}
