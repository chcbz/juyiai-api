package cn.jia.user.service.impl;

import cn.jia.isp.entity.LdapUser;
import cn.jia.isp.service.LdapUserService;
import cn.jia.user.dao.UserInfoDao;
import cn.jia.user.entity.UserEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class UserDirectoryMirrorTest {
    private static final String UID = "0123456789abcdef0123456789abcdef";
    private final UserInfoDao users = mock(UserInfoDao.class);
    private final LdapUserService ldap = mock(LdapUserService.class);
    private final UserDirectoryMirror mirror = new UserDirectoryMirror(users, Optional.of(ldap), Optional.empty());

    @BeforeEach void begin() {
        TransactionSynchronizationManager.initSynchronization();
        when(users.selectById(7L)).thenReturn(new UserEntity().setId(7L).setJiacn(UID).setOpenid("wx"));
    }

    @AfterEach void close() {
        TransactionSynchronizationManager.clearSynchronization();
        mirror.destroy();
    }

    @Test void rollbackDoesNotContactDirectory() {
        mirror.afterCommit(7L, UID, null);
        TransactionSynchronizationUtils.triggerAfterCompletion(1);
        verifyNoInteractions(users, ldap);
    }

    @Test void outageDoesNotBlockCommitAndNextUpsertRepairsMissingMirror() throws Exception {
        var request = Thread.currentThread();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(ldap.search(any())).thenAnswer(call -> {
            assertNotSame(request, Thread.currentThread());
            entered.countDown();
            release.await(3, TimeUnit.SECONDS);
            throw new IllegalStateException("directory offline");
        }).thenReturn(List.of());
        mirror.afterCommit(7L, UID, null);
        mirror.afterCommit(7L, UID, null);
        verifyNoInteractions(users, ldap);
        TransactionSynchronizationUtils.triggerAfterCommit();
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        release.countDown();
        verify(ldap, timeout(3000)).createMirror(argThat(u -> UID.equals(u.getUid()) && "wx".equals(u.getOpenid())));
    }

    @Test void conflictingUidIsNeverLinkedAndMissingNicknameIsPreserved() {
        var existing = new LdapUser(UID);
        existing.setNickname("保留");
        when(ldap.search(any())).thenReturn(List.of(new LdapUser("other"))).thenReturn(List.of(existing));
        mirror.afterCommit(7L, UID, null);
        mirror.afterCommit(7L, UID, null);
        TransactionSynchronizationUtils.triggerAfterCommit();
        verify(ldap, timeout(3000)).modifyLdapUser(existing);
        verify(ldap, times(1)).modifyLdapUser(any());
        verify(ldap, never()).createMirror(any());
        assertEquals("保留", existing.getNickname());
    }

    @Test void rejectedSubmissionCannotFailCommit() {
        mirror.afterCommit(7L, UID, null);
        mirror.destroy();
        assertDoesNotThrow(TransactionSynchronizationUtils::triggerAfterCommit);
        verifyNoInteractions(users, ldap);
    }
}
