package cn.jia.user.service.impl;

import cn.jia.core.util.StringUtil;
import cn.jia.isp.entity.LdapUser;
import cn.jia.isp.service.LdapUserGroupService;
import cn.jia.isp.service.LdapUserService;
import cn.jia.user.dao.UserInfoDao;
import cn.jia.user.entity.UserEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Best effort only. A later upsert reads the latest committed profile, not an old queued patch. */
@Component
class UserDirectoryMirror implements DisposableBean {
    private static final Logger log = LoggerFactory.getLogger(UserDirectoryMirror.class);
    private final UserInfoDao users;
    private final Optional<LdapUserService> directory;
    private final Optional<LdapUserGroupService> groups;
    // Never run LDAP on the request thread, even when the directory stalls.
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128), Thread.ofPlatform().daemon().inheritInheritableThreadLocals(false)
                    .name("user-directory-mirror").factory());

    UserDirectoryMirror(UserInfoDao users, Optional<LdapUserService> directory, Optional<LdapUserGroupService> groups) {
        this.users = users;
        this.directory = directory;
        this.groups = groups;
    }

    void afterCommit(Long id, String uid, String registrationClient) {
        if (directory.isEmpty() || !TransactionSynchronizationManager.isSynchronizationActive()) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                try {
                    worker.execute(() -> {
                        try {
                            project(id, uid, registrationClient);
                        } catch (RuntimeException failure) {
                            log.warn("LDAP profile sync failed: {}", failure.getClass().getSimpleName());
                        }
                    });
                } catch (RejectedExecutionException busy) {
                    log.warn("LDAP profile sync skipped: worker unavailable");
                }
            }
        });
    }

    private void project(Long id, String uid, String registrationClient) {
        UserEntity user = users.selectById(id);
        if (user == null || !uid.equals(user.getJiacn())) return;
        LdapUserService ldap = directory.orElseThrow();
        LdapUser key = new LdapUser(uid);
        if (StringUtil.isNotEmpty(user.getPhone())) key.setTelephoneNumber(user.getPhone());
        if (StringUtil.isNotEmpty(user.getEmail())) key.setEmail(user.getEmail());
        if (StringUtil.isNotEmpty(user.getOpenid())) key.setOpenid(user.getOpenid());
        if (StringUtil.isNotEmpty(user.getWeixinid())) key.setWeixinid(user.getWeixinid());
        if (StringUtil.isNotEmpty(user.getGithubid())) key.setGithubid(user.getGithubid());
        var matches = ldap.search(key);
        if (matches.size() > 1 || (!matches.isEmpty() && !uid.equals(matches.getFirst().getUid()))) {
            log.warn("LDAP profile sync skipped: conflicting directory identity");
            return;
        }
        LdapUser target = matches.isEmpty() ? key : matches.getFirst();
        if (key.getTelephoneNumber() != null) target.setTelephoneNumber(key.getTelephoneNumber());
        if (key.getEmail() != null) target.setEmail(key.getEmail());
        if (key.getOpenid() != null) target.setOpenid(key.getOpenid());
        if (key.getWeixinid() != null) target.setWeixinid(key.getWeixinid());
        if (key.getGithubid() != null) target.setGithubid(key.getGithubid());
        if (StringUtil.isNotEmpty(user.getNickname())) target.setNickname(user.getNickname());
        if (StringUtil.isNotEmpty(user.getCountry())) target.setCountry(user.getCountry());
        if (StringUtil.isNotEmpty(user.getProvince())) target.setProvince(user.getProvince());
        if (StringUtil.isNotEmpty(user.getCity())) target.setCity(user.getCity());
        if (user.getSex() != null) target.setSex(user.getSex());
        if (!matches.isEmpty()) {
            ldap.modifyLdapUser(target);
            return;
        }
        String cn = StringUtil.firstNotEmpty(user.getUsername(), user.getPhone(), user.getEmail(),
                user.getOpenid(), user.getWeixinid(), user.getGithubid(), uid);
        target.setCn(cn);
        target.setSn(cn);
        ldap.createMirror(target);
        if (StringUtil.isNotEmpty(registrationClient) && groups.isPresent()) {
            var group = groups.get().findByClientId(registrationClient);
            if (group != null) groups.get().addUser(group, target.getDn());
        }
    }

    @Override public void destroy() {
        worker.shutdownNow();
    }
}
