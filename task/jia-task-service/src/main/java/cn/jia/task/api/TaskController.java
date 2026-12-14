package cn.jia.task.api;

import cn.jia.core.entity.JsonRequest;
import cn.jia.core.security.FixedTenantAdmissionPolicy;

import cn.jia.core.context.EsContextHolder;
import cn.jia.core.entity.JsonRequestPage;
import cn.jia.core.entity.JsonResult;
import cn.jia.core.entity.JsonResultPage;
import cn.jia.task.entity.TaskDetailEntity;
import cn.jia.task.entity.TaskDetailVO;
import cn.jia.task.entity.TaskPlanEntity;
import cn.jia.task.entity.TaskPlanVO;
import cn.jia.task.service.TaskService;
import com.github.pagehelper.PageInfo;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.Optional;

/**
 * 任务计划接口
 */
@RestController
@RequestMapping("/task")
public class TaskController {

    @Autowired
    private TaskService taskService;

    @Autowired(required=false)
    private cn.jia.task.scheduling.TaskPlanProjection projection;

    private String owner() {
        var context=EsContextHolder.getContext();
        tenantPolicy.tenantForClient(context.getClientId());
        String owner=context.getJiacn();
        if (owner==null || owner.isBlank() || "0".equals(owner))
            throw new org.springframework.security.access.AccessDeniedException("Missing plan owner");
        return owner;
    }

    private TaskPlanEntity owned(Long id) {
        var plan=taskService.getInOwnerScope(tenantPolicy.businessTenantId(),
                EsContextHolder.getContext().getClientId(),owner(),id);
        if (plan==null) throw new org.springframework.security.access.AccessDeniedException("Plan unavailable");
        return plan;
    }

    @Autowired
    private FixedTenantAdmissionPolicy tenantPolicy;

    /**
     * 获取任务信息
     *
     * @param id 任务ID
     * @return JsonResult
     */
    @PreAuthorize("hasAuthority('task-get')")
    @RequestMapping(value = "/get", method = RequestMethod.GET)
    public Object findById(@RequestParam(name = "id") Long id) throws Exception {
        TaskPlanEntity task = owned(id);
        return JsonResult.success(task);
    }

    /**
     * 创建任务
     *
     * @param task 任务信息
     * @return JsonResult
     */
    @PreAuthorize("hasAuthority('task-create')")
    @RequestMapping(value = "/create", method = RequestMethod.POST)
    public Object create(@RequestBody JsonRequest<TaskPlanEntity> protocolRequest) {
        TaskPlanEntity task = protocolRequest == null ? null : protocolRequest.data();
        task.setTenantId(tenantPolicy.businessTenantId());
        task.setClientId(EsContextHolder.getContext().getClientId());
        task.setId(null);
        task.setJiacn(owner());
        taskService.create(task);
        return JsonResult.success();
    }

    /**
     * 更新任务信息
     *
     * @param task 任务信息
     * @return JsonResult
     */
    @PreAuthorize("hasAuthority('task-update')")
    @RequestMapping(value = "/update", method = RequestMethod.POST)
    public Object update(@RequestBody JsonRequest<TaskPlanEntity> protocolRequest) {
        TaskPlanEntity task = protocolRequest == null ? null : protocolRequest.data();
        task.setTenantId(tenantPolicy.businessTenantId());
        task.setJiacn(owned(task.getId()).getJiacn());
        task.setClientId(EsContextHolder.getContext().getClientId());
        taskService.update(task);
        return JsonResult.success();
    }

    /**
     * 删除任务
     *
     * @param id 任务ID
     * @return JsonResult
     */
    @PreAuthorize("hasAuthority('task-delete')")
    @RequestMapping(value = "/delete", method = RequestMethod.DELETE)
    public Object delete(@RequestParam(name = "id") Long id) {
        owned(id);
        taskService.delete(id);
        return JsonResult.success();
    }

    /**
     * 取消任务
     *
     * @param id 任务ID
     * @return JsonResult
     */
    @PreAuthorize("hasAuthority('task-cancel')")
    @RequestMapping(value = "/cancel", method = RequestMethod.DELETE)
    public Object cancel(@RequestParam(name = "id") Long id) {
        owned(id);
        taskService.cancel(id);
        return JsonResult.success();
    }

    /**
     * 获取所有任务信息
     *
     * @return 任务列表
     */
    @PreAuthorize("hasAuthority('task-search')")
    @RequestMapping(value = "/search", method = RequestMethod.POST)
    public Object search(@RequestBody JsonRequest<JsonRequestPage<TaskPlanVO>> protocolRequest) {
        JsonRequestPage<TaskPlanVO> page = protocolRequest == null ? null : protocolRequest.data();
        TaskPlanVO plan = Optional.ofNullable(page.getSearch()).orElse(new TaskPlanVO());
        plan.setJiacn(owner());
        plan.setTenantId(tenantPolicy.businessTenantId());
        plan.setClientId(EsContextHolder.getContext().getClientId());
        PageInfo<TaskPlanEntity> taskList = taskService.findPage(plan, page.getPageNum(), page.getPageSize(), page.getOrderBy());
        JsonResultPage<TaskPlanEntity> result = JsonResultPage.page(taskList.getList(), taskList.getPageNum(), taskList.getPageSize(), taskList.getTotal());
        return result;
    }

    /**
     * 获取所有任务信息
     *
     * @return 任务明细列表
     */
    @PreAuthorize("isAuthenticated()")
    @RequestMapping(value = "/item/search", method = RequestMethod.POST)
    public Object searchItem(@RequestBody JsonRequest<JsonRequestPage<TaskDetailVO>> protocolRequest) {
        JsonRequestPage<TaskDetailVO> page = protocolRequest == null ? null : protocolRequest.data();
        TaskDetailVO item = Optional.ofNullable(page.getSearch()).orElse(new TaskDetailVO());
        item.setTenantId(tenantPolicy.businessTenantId());
        item.setJiacn(owner());
        item.setClientId(EsContextHolder.getContext().getClientId());
        if (item.getStatus()==null) item.setStatus(1);
        if (projection!=null && item.getTimeEnd()!=null && item.getTimeStart()!=null && item.getTimeStart()<item.getTimeEnd())
            projection.calendar(item.getClientId(),item.getJiacn(),item.getTimeEnd());
        PageInfo<TaskDetailEntity> taskList = taskService.findItems(item, page.getPageNum(), page.getPageSize(), page.getOrderBy());
        JsonResultPage<TaskDetailEntity> result = JsonResultPage.page(taskList.getList(), taskList.getPageNum(), taskList.getPageSize(), taskList.getTotal());
        return result;
    }
}
