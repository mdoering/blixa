package org.catalogueoflife.editor.config;

import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.defaults.DefaultSqlSessionFactory;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.stereotype.Component;

// Mappers that send their writes to the database in batches, for jobs that write thousands of rows.
// They take part in the caller's transaction and need one. A write only happens at flush(), or when
// the transaction commits: flush before reading what was written, before writing with an ordinary
// mapper what depends on it, and every thousand rows or so to keep the queue short. Rows of one table
// have to be written in a row; every change of statement starts a new batch.
@Component
public class BatchSession {

  private final SqlSessionTemplate session;

  // MyBatis allows one kind of session per factory in a transaction. The factory of its own lets these
  // mappers be used next to the ordinary ones, on the same connection.
  public BatchSession(SqlSessionFactory factory) {
    this.session = new SqlSessionTemplate(new DefaultSqlSessionFactory(factory.getConfiguration()),
        ExecutorType.BATCH);
  }

  public <M> M mapper(Class<M> type) {
    return session.getMapper(type);
  }

  public void flush() {
    session.flushStatements();
  }
}
