package cn.jia.task.service.impl;

import cn.jia.core.service.BaseServiceImpl;
import cn.jia.core.util.DateUtil;
import cn.jia.task.scheduling.TaskPlanRules;
import cn.jia.task.common.TaskConstants;
import cn.jia.task.dao.TaskDetailDao;
import cn.jia.task.dao.TaskItemDao;
import cn.jia.task.dao.TaskPlanDao;
import cn.jia.task.entity.*;
import cn.jia.task.service.TaskService;
import com.github.pagehelper.PageHelper;
import com.github.pagehelper.PageInfo;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import org.springframework.transaction.annotation.Transactional;

/**
 * @author chc
 */
@Service
public class TaskServiceImpl extends BaseServiceImpl<TaskPlanDao, TaskPlanEntity> implements TaskService {
	@Autowired
	private TaskItemDao taskItemDao;
	@Autowired
	private TaskDetailDao taskDetailDao;

	@Override
	@Transactional
	public TaskPlanEntity create(TaskPlanEntity task) {
		//保存任务信息
		baseDao.insert(task);
		//保存任务执行明细
		saveItems(task);
		return task;
	}

	/**
	 * 保存任务执行明细
	 *
	 * @param task 任务计划
	 */
	private void saveItems(TaskPlanEntity task) {
		if(TaskConstants.TASK_PERIOD_ALLTIME.equals(task.getPeriod())) {
			TaskItemEntity item = itemFor(task);
			item.setPlanId(task.getId());
			item.setStatus(TaskConstants.TASK_STATUS_ENABLE);
			taskItemDao.insert(item);
		} else {
			// Alert queries and financial views still consume this projection. Do not arm a second timer.
			var rule = TaskPlanRules.compile(task);
			var calculator = rule.calculator();
			long cursor = Math.subtractExact(rule.start(), 1);
			for (Long time = calculator.next(cursor, 0); time != null; time = calculator.next(time, 0)) {
				TaskItemEntity item = itemFor(task);
				item.setPlanId(task.getId());
				item.setExecuteTime(time);
				if (TaskConstants.TASK_PERIOD_DATE.equals(task.getPeriod()) || TaskConstants.COMMON_YES.equals(task.getLunar()))
					item.setStatus(TaskConstants.TASK_STATUS_ENABLE);
				taskItemDao.insert(item);
			}
		}
	}

	private TaskItemEntity itemFor(TaskPlanEntity task) {
		TaskItemEntity item = new TaskItemEntity();
		// The persisted parent, not request-thread context, owns all generated items.
		item.setTenantId(task.getTenantId());
		item.setClientId(task.getClientId());
		return item;
	}

	@Override
	public TaskPlanEntity getInOwnerScope(
			String tenantId, String clientId, String ownerJiacn, Long id) {
		return baseDao.findInOwnerScope(tenantId, clientId, ownerJiacn, id);
	}

    @Override
    public boolean updateSummaryInOwnerScope(String tenantId, String clientId, String ownerJiacn,
            Long id, String title, String description) {
        if (baseDao.findInOwnerScope(tenantId, clientId, ownerJiacn, id)==null) return false;
        var summary=new TaskPlanEntity();summary.setId(id);summary.setName(title);summary.setDescription(description);
        return baseDao.updateById(summary)==1;
    }

	@Override
	@Transactional
	public TaskPlanEntity update(TaskPlanEntity task) {
		//保存任务信息
		baseDao.updateById(task);
		//清空原有任务执行明细
		taskItemDao.deleteByPlan(task.getId());
		//保存任务执行明细
		saveItems(task);
		return task;
	}

	@Override
	public PageInfo<TaskDetailEntity> findItems(TaskDetailVO example, int pageNum, int pageSize, String orderBy) {
		PageHelper.startPage(pageNum, pageSize, orderBy);
		return PageInfo.of(taskDetailDao.selectByEntity(example));
	}

	@Override
	public void cancel(Long id) {
		//失效当前任务
		TaskPlanEntity task = new TaskPlanEntity();
		task.setId(id);
		task.setStatus(TaskConstants.TASK_STATUS_DISABLE);
		baseDao.updateById(task);
		//失效还没有执行的任务明细
		Long now = DateUtil.nowTime();
		taskItemDao.cancelByPlan(id, now);
	}

}
