package cn.jia.isp.service.impl;

import cn.jia.isp.entity.LdapUser;
import org.junit.jupiter.api.Test;
import org.springframework.ldap.core.LdapTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LdapUserMirrorTest {
    @Test void onlyProjectionCanKeepMysqlUidAndItCannotSupplyCredentialsOrDn() {
        var template = mock(LdapTemplate.class);
        var service = new LdapUserServiceImpl();
        ReflectionTestUtils.setField(service, "ldapTemplate", template);
        String uid = "0123456789abcdef0123456789abcdef";
        var projection = new LdapUser(uid);
        projection.setDn(new LdapUser("other").getDn());
        projection.setUserPassword(new byte[]{1});
        assertThrows(IllegalArgumentException.class, () -> service.createMirror(projection));
        assertThrows(IllegalArgumentException.class, () -> service.createMirror(new LdapUser("other")));
        verifyNoInteractions(template);
        projection.setUserPassword(null);
        service.createMirror(projection);
        verify(template).create(projection);
        assertEquals(new LdapUser(uid).getDn(), projection.getDn());
        assertEquals(uid, projection.getUid());
        assertNotEquals(uid, service.create(new LdapUser(uid)).getUid());
    }
}
