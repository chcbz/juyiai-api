package cn.jia.user.service.impl;

import cn.jia.core.context.EsContextHolder;
import cn.jia.core.exception.EsRuntimeException;
import cn.jia.point.service.PointAccountService;
import cn.jia.core.service.BaseServiceImpl;
import cn.jia.core.util.DataUtil;
import cn.jia.core.util.PasswordUtil;
import cn.jia.core.util.StringUtil;
import cn.jia.isp.entity.IspFileEntity;
import cn.jia.isp.enums.IspFileTypeEnum;
import cn.jia.isp.service.FileService;
import cn.jia.user.common.UserConstants;
import cn.jia.user.common.UserErrorConstants;
import cn.jia.user.dao.UserGroupRelDao;
import cn.jia.user.dao.UserInfoDao;
import cn.jia.user.dao.UserOrgRelDao;
import cn.jia.user.dao.UserRoleRelDao;
import cn.jia.user.dao.UserRelationRow;
import cn.jia.user.entity.*;
import cn.jia.user.service.UserService;
import com.github.pagehelper.PageHelper;
import com.github.pagehelper.PageInfo;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import cn.jia.core.util.CollectionUtil;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

@Service
public class UserServiceImpl extends BaseServiceImpl<UserInfoDao, UserEntity> implements UserService {
    @Autowired
    private PointAccountService pointAccounts;
    @Autowired
    private UserBusinessMembership businessMembership;
    @Autowired
    private UserRoleRelDao userRoleRelDao;
    @Autowired
    private UserOrgRelDao userOrgRelDao;
    @Autowired
    private UserGroupRelDao userGroupRelDao;
    @Autowired
    private UserDirectoryMirror directoryMirror;
    @Autowired(required = false)
    private FileService fileService;

    @Override
    @Transactional
    public UserEntity create(UserEntity user) {
        stripAccountSecurityMutation(user);
        user.setJiacn(DataUtil.getUuid());
        // 检查用户是否已存在
        if (isUserExist(user)) {
            throw new EsRuntimeException(UserErrorConstants.USER_HAS_EXIST);
        }
        
        // 创建新用户
        createUserWithDefaultRole(user);
        return user;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean delete(java.io.Serializable id) {
        boolean deleted = super.delete(id);
        if (deleted) businessMembership.removeForDeletedIdentity(id);
        return deleted;
    }

    @Override
    public UserEntity update(UserEntity user) {
        stripAccountSecurityMutation(user);
        return super.update(user);
    }

    /**
     * 增加或减少用户积分
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void changePoint(String jiacn, int add) {
        changePointAndGet(jiacn, add);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public int changePointAndGet(String jiacn, int add) {
        if (jiacn == null || jiacn.isBlank() || findOwnIdentityByExactJiacn(jiacn) == null) {
            throw new EsRuntimeException(UserErrorConstants.USER_NOT_EXIST);
        }
        return pointAccounts.changeAndGet(jiacn, add);
    }

    @Override
    public void changeRole(UserVO user) {
        handleChangeRelation(user.getId(), user.getRoleIds(), 
            userRoleRelDao::selectByUserId,
            roleId -> {
                RoleRelEntity rel = new RoleRelEntity();
                rel.setUserId(user.getId());
                rel.setRoleId(roleId);
                return rel;
            },
            userRoleRelDao::insertBatch,
            userRoleRelDao::deleteBatchIds
        );
    }

    @Override
    @Transactional
    public void changeGroup(UserVO user) {
        handleChangeRelation(user.getId(), user.getGroupIds(),
            userGroupRelDao::selectByUserId,
            groupId -> {
                GroupRelEntity rel = new GroupRelEntity();
                rel.setUserId(user.getId());
                rel.setGroupId(groupId);
                return rel;
            },
            userGroupRelDao::insertBatch,
            userGroupRelDao::deleteBatchIds
        );
    }

    @Override
    public void changeOrg(UserVO user) {
        handleChangeRelation(user.getId(), user.getOrgIds(),
            userOrgRelDao::selectByUserId,
            orgId -> {
                OrgRelEntity rel = new OrgRelEntity();
                rel.setUserId(user.getId());
                rel.setOrgId(orgId);
                return rel;
            },
            userOrgRelDao::insertBatch,
            userOrgRelDao::deleteBatchIds
        );
    }

    @Override
    public PageInfo<UserEntity> listByRoleId(Long roleId, int pageNum, int pageSize, String orderBy) {
        return getPageInfo(pageNum, pageSize, orderBy, () -> baseDao.selectByRole(roleId));
    }

    @Override
    public PageInfo<UserEntity> listByGroupId(Long groupId, int pageNum, int pageSize, String orderBy) {
        return getPageInfo(pageNum, pageSize, orderBy, () -> baseDao.selectByGroup(groupId));
    }

    @Override
    public PageInfo<UserEntity> listByOrgId(Long orgId, int pageNum, int pageSize, String orderBy) {
        return getPageInfo(pageNum, pageSize, orderBy, () -> baseDao.selectByOrg(orgId));
    }

    @Override
    public UserEntity findByJiacn(String jiacn) {
        return baseDao.selectByJiacn(jiacn);
    }

    @Override
    public UserEntity findOwnIdentityByExactJiacn(String jiacn) {
        List<UserEntity> matches = baseDao.selectOwnIdentityByExactJiacn(jiacn);
        if (matches == null || matches.isEmpty()) return null;
        if (matches.size() != 1) {
            throw new IllegalStateException("ambiguous authenticated user identity");
        }
        return matches.getFirst();
    }

    @Override
    public UserEntity findByOpenid(String openid) {
        return baseDao.selectByOpenid(openid);
    }

    @Override
    public UserEntity findByPhone(String phone) {
        return baseDao.selectByPhone(phone);
    }

    private List<UserEntity> searchUsers(UserEntity user) {
        return baseDao.searchByExample(user, businessMembership.tenantId());
    }

    @Override
    public List<UserEntity> search(UserEntity user) {
        return searchUsers(user);
    }

    @Override
    public PageInfo<UserEntity> search(UserEntity user, int pageNum, int pageSize, String orderBy) {
        return getPageInfo(pageNum, pageSize, orderBy, () -> searchUsers(user));
    }

    @Override
    public PageInfo<UserEntity> findListPage(UserVO user, int pageNum, int pageSize, String orderBy) {
        return getPageInfo(pageNum, pageSize, orderBy, () -> baseDao.selectForList(user, businessMembership.tenantId()));
    }

    @Override
    public Map<Long, UserRelationIds> findRelationIds(List<Long> userIds) {
        if (CollectionUtil.isNullOrEmpty(userIds)) {
            return Map.of();
        }
        List<Long> boundedIds = userIds.stream()
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        if (boundedIds.isEmpty()) {
            return Map.of();
        }

        Map<Long, MutableRelationIds> relations = new LinkedHashMap<>();
        boundedIds.forEach(userId -> relations.put(userId, new MutableRelationIds()));
        for (UserRelationRow row : baseDao.selectRelationsByUserIds(boundedIds)) {
            if (row == null || row.userId() == null || row.relationType() == null || row.relationId() == null) {
                throw new IllegalStateException("invalid user relation row");
            }
            MutableRelationIds target = relations.get(row.userId());
            if (target == null) {
                throw new IllegalStateException("relation query returned an unrequested user");
            }
            switch (row.relationType()) {
                case "ROLE" -> target.roleIds.add(row.relationId());
                case "ORG" -> target.orgIds.add(row.relationId());
                case "GROUP" -> target.groupIds.add(row.relationId());
                default -> throw new IllegalStateException("unknown user relation type");
            }
        }

        Map<Long, UserRelationIds> result = new LinkedHashMap<>();
        relations.forEach((userId, ids) -> result.put(userId,
                new UserRelationIds(ids.roleIds, ids.orgIds, ids.groupIds)));
        return Map.copyOf(result);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void sync(List<UserEntity> userList) {
        for (UserEntity user : userList) {
            stripAccountSecurityMutation(user);
            upsert(user);
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public UserEntity upsert(UserEntity user) {
        stripAccountSecurityMutation(user);
        // 处理本地用户
        UserEntity searchUser = new UserEntity();
        searchUser.setJiacn(user.getJiacn());
        searchUser.setPhone(user.getPhone());
        searchUser.setEmail(user.getEmail());
        searchUser.setOpenid(user.getOpenid());
        searchUser.setWeixinid(user.getWeixinid());
        searchUser.setGithubid(user.getGithubid());
        List<UserEntity> curUser = baseDao.searchByExample(searchUser);

        if (CollectionUtil.isNullOrEmpty(curUser)) {
            handleNewUserCreation(user);
        } else {
            // OR across identifiers must not silently select one of several accounts.
            if (curUser.size() != 1) throw new EsRuntimeException(UserErrorConstants.USER_HAS_EXIST);
            handleExistingUserUpdate(user, curUser.getFirst());
            businessMembership.ensure(user.getId(), EsContextHolder.getContext().getClientId());
            directoryMirror.afterCommit(user.getId(), user.getJiacn(), null);
        }

        return user;
    }

    @Override
    public List<Long> findRoleIds(Long userId) {
        return extractIds(userRoleRelDao.selectByUserId(userId), RoleRelEntity::getRoleId);
    }

    @Override
    public List<Long> findOrgIds(Long userId) {
        return extractIds(userOrgRelDao.selectByUserId(userId), OrgRelEntity::getOrgId);
    }

    @Override
    public List<Long> findGroupIds(Long userId) {
        return extractIds(userGroupRelDao.selectByUserId(userId), GroupRelEntity::getGroupId);
    }

    @Override
    public UserEntity findByUsername(String username) {
        return baseDao.selectByUsername(username);
    }

    @Override
    public void changePassword(Long userId, String oldPassword, String newPassword) {
        UserEntity user = baseDao.selectById(userId);
        if (user == null) {
            throw new EsRuntimeException(UserErrorConstants.USER_NOT_EXIST);
        }
        if (!PasswordUtil.validatePassword(oldPassword, user.getPassword())) {
            throw new EsRuntimeException(UserErrorConstants.OLD_PASSWORD_WRONG);
        }
        UserEntity upUser = new UserEntity();
        upUser.setId(userId);
        upUser.setPassword(PasswordUtil.encode(newPassword));
        baseDao.updateById(upUser);
    }

    @Override
    public void resetPassword(String phone, String newPassword) {
        UserEntity user = baseDao.selectByPhone(phone);
        if (user == null) {
            throw new EsRuntimeException(UserErrorConstants.USER_NOT_EXIST);
        }

        UserEntity upUser = new UserEntity();
        upUser.setId(user.getId());
        upUser.setPassword(PasswordUtil.encode(newPassword));
        baseDao.updateById(upUser);
    }

    @Override
    public void setDefaultOrg(Long userId) {
        UserEntity user = baseDao.selectById(userId);
        List<OrgRelEntity> orgRelList = userOrgRelDao.selectByUserId(userId);
        if (!orgRelList.isEmpty()) {
            UserEntity upUser = new UserEntity();
            upUser.setId(user.getId());
            //如果用户还没有设置默认职位，则默认第一个职位
            if (user.getPosition() == null) {
                upUser.setPosition(String.valueOf(orgRelList.getFirst().getOrgId()));
                baseDao.updateById(upUser);
            } else { //如果用户当前职位已失效，则默认第一个职位
                boolean avail = false;
                for (OrgRelEntity rel : orgRelList) {
                    if (user.getPosition().equals(String.valueOf(rel.getOrgId()))) {
                        avail = true;
                        break;
                    }
                }
                if (!avail) {
                    upUser.setPosition(String.valueOf(orgRelList.getFirst().getOrgId()));
                    baseDao.updateById(upUser);
                }
            }
        }
    }

    /**
     * 检查用户是否已存在
     * @param user 用户实体
     * @return 是否存在
     */
    private boolean isUserExist(UserEntity user) {
        UserEntity searchUser = new UserEntity();
        searchUser.setJiacn(user.getJiacn());
        searchUser.setPhone(StringUtil.isEmpty(user.getPhone()) ? null : user.getPhone());
        searchUser.setEmail(StringUtil.isEmpty(user.getEmail()) ? null : user.getEmail());
        searchUser.setOpenid(StringUtil.isEmpty(user.getOpenid()) ? null : user.getOpenid());
        searchUser.setWeixinid(StringUtil.isEmpty(user.getWeixinid()) ? null : user.getWeixinid());
        searchUser.setGithubid(StringUtil.isEmpty(user.getGithubid()) ? null : user.getGithubid());
        List<UserEntity> curUser = baseDao.searchByExample(searchUser);
        return CollectionUtil.isNotNullOrEmpty(curUser);
    }

    /**
     * 创建用户并设置默认角色
     * @param user 用户实体
     */
    private void createUserWithDefaultRole(UserEntity user) {
        user.setPassword(StringUtil.isNotEmpty(user.getPassword()) ? PasswordUtil.encode(user.getPassword()) : null);
        if (baseDao.insert(user) != 1) throw new IllegalStateException("User insert failed");
        businessMembership.ensure(user.getId(), EsContextHolder.getContext().getClientId());
        RoleRelEntity rel = new RoleRelEntity();
        rel.setRoleId(UserConstants.DEFAULT_ROLE_ID);
        rel.setUserId(user.getId());
        if (userRoleRelDao.insert(rel) != 1) throw new IllegalStateException("Default role insert failed");
        directoryMirror.afterCommit(user.getId(), user.getJiacn(), EsContextHolder.getContext().getClientId());
    }

    /**
     * 处理关系变更的通用方法
     * @param userId 用户ID
     * @param newIds 新的关系ID列表
     * @param selectFunction 查询现有关系的函数
     * @param createFunction 创建关系实体的函数
     * @param insertFunction 批量插入函数
     * @param deleteFunction 批量删除函数
     * @param <T> 关系实体类型
     * @param <ID> ID类型
     */
    private <T, ID> void handleChangeRelation(
            Long userId,
            List<ID> newIds,
            java.util.function.Function<Long, List<T>> selectFunction,
            java.util.function.Function<ID, T> createFunction,
            java.util.function.Consumer<List<T>> insertFunction,
            java.util.function.Consumer<List<T>> deleteFunction) {
        
        List<T> currentRels = selectFunction.apply(userId);
        List<T> addList = new ArrayList<>();
        List<T> cancelList = new ArrayList<>();
        
        // 查找需要添加的关系
        newIds.stream()
            .filter(id -> currentRels.stream().noneMatch(rel -> isSameId(rel, id)))
            .map(createFunction)
            .forEach(addList::add);
        
        if (!addList.isEmpty()) {
            insertFunction.accept(addList);
        }
        
        // 查找需要取消的关系
        currentRels.stream()
            .filter(rel -> newIds.stream().noneMatch(id -> isSameId(rel, id)))
            .forEach(cancelList::add);
        
        if (!cancelList.isEmpty()) {
            deleteFunction.accept(cancelList);
        }
    }

    /**
     * 判断关系实体和ID是否匹配
     */
    private boolean isSameId(Object rel, Object id) {
        if (rel instanceof RoleRelEntity) {
            return ((RoleRelEntity) rel).getRoleId().equals(id);
        } else if (rel instanceof GroupRelEntity) {
            return ((GroupRelEntity) rel).getGroupId().equals(id);
        } else if (rel instanceof OrgRelEntity) {
            return ((OrgRelEntity) rel).getOrgId().equals(id);
        }
        return false;
    }

    /**
     * 获取分页信息的通用方法
     * @param pageNum 页码
     * @param pageSize 每页大小
     * @param dataSupplier 数据提供者
     * @return 分页信息
     */
    private PageInfo<UserEntity> getPageInfo(int pageNum, int pageSize, String orderBy, Supplier<List<UserEntity>> dataSupplier) {
        PageHelper.startPage(pageNum, pageSize, orderBy);
        return PageInfo.of(dataSupplier.get());
    }

    private void handleNewUserCreation(UserEntity user) {
        user.setJiacn(DataUtil.getUuid());
        String avatarFileUri = Optional.ofNullable(user.getAvatar()).orElse("");
        if (avatarFileUri.startsWith("http")) {
            IspFileEntity ispFileEntity = fileService.create(avatarFileUri,
                    IspFileTypeEnum.FILE_TYPE_AVATAR, user.getJiacn() + ".jpg");
            user.setAvatar(ispFileEntity.getUri());
        }
        createUserWithDefaultRole(user);
    }

    /**
     * 处理现有用户更新
     * @param user 用户实体
     * @param existingUser 现有用户
     */
    private void handleExistingUserUpdate(UserEntity user, UserEntity existingUser) {
        if (StringUtil.isEmpty(existingUser.getJiacn())) throw new EsRuntimeException(UserErrorConstants.USER_NOT_EXIST);
        // Search also matches partial email/phone and may use case-insensitive collation.
        // A provider login must match a concrete provider identifier, never just a profile field.
        if (StringUtil.isNotEmpty(user.getGithubid()) && !user.getGithubid().equals(existingUser.getGithubid())) {
            throw new EsRuntimeException(UserErrorConstants.USER_HAS_EXIST);
        }
        boolean hasOpenId = StringUtil.isNotEmpty(user.getOpenid());
        boolean hasUnionId = StringUtil.isNotEmpty(user.getWeixinid());
        if ((hasOpenId || hasUnionId) && !(hasOpenId && user.getOpenid().equals(existingUser.getOpenid()))
                && !(hasUnionId && user.getWeixinid().equals(existingUser.getWeixinid()))) {
            throw new EsRuntimeException(UserErrorConstants.USER_HAS_EXIST);
        }
        user.setJiacn(existingUser.getJiacn());
        user.setId(existingUser.getId());
        if (StringUtil.isNotEmpty(existingUser.getSubscribe()) && StringUtil.isNotEmpty(user.getSubscribe())) {
            List<String> subscribe = new ArrayList<>(Arrays.asList(existingUser.getSubscribe().split(",")));
            if (!subscribe.contains(user.getSubscribe())) subscribe.add(user.getSubscribe());
            user.setSubscribe(String.join(",", subscribe));
        }
        if (baseDao.updateById(user) != 1) throw new IllegalStateException("User update failed");
        user.setUsername(existingUser.getUsername());
        user.setUpdateTime(existingUser.getUpdateTime());
    }

    private static void stripAccountSecurityMutation(UserEntity user) {
        if (user != null) {
            user.setPoint(null);
            user.setTenantId(null);
            user.setClientId(null);
            user.setAccountState(null);
            user.setAuthEpoch(null);
        }
    }

    /**
     * 提取ID列表的通用方法
     * @param entities 实体列表
     * @param idExtractor ID提取函数
     * @param <T> 实体类型
     * @param <ID> ID类型
     * @return ID列表
     */
    private <T, ID> List<ID> extractIds(List<T> entities, java.util.function.Function<T, ID> idExtractor) {
        List<ID> ids = new ArrayList<>();
        for (T entity : entities) {
            ids.add(idExtractor.apply(entity));
        }
        return ids;
    }

    private static final class MutableRelationIds {
        private final List<Long> roleIds = new ArrayList<>();
        private final List<Long> orgIds = new ArrayList<>();
        private final List<Long> groupIds = new ArrayList<>();
    }

}
