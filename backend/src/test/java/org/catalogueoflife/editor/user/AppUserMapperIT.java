package org.catalogueoflife.editor.user;

import static org.assertj.core.api.Assertions.assertThat;

import org.catalogueoflife.editor.support.AbstractPostgresIT;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class AppUserMapperIT extends AbstractPostgresIT {

  @Autowired AppUserMapper mapper;

  @Test
  void insertsAndReadsBackByOrcid() {
    AppUser u = new AppUser();
    u.setUsername("0000-0002-1694-233X");
    u.setOrcid("0000-0002-1694-233X");
    u.setDisplayName("Josiah Müller");

    mapper.insert(u);

    assertThat(u.getId()).isNotNull();
    AppUser found = mapper.findByOrcid("0000-0002-1694-233X");
    assertThat(found).isNotNull();
    assertThat(found.getDisplayName()).isEqualTo("Josiah Müller");
    assertThat(found.getId()).isEqualTo(u.getId());
  }
}
