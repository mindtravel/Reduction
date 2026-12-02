package com.mindtravel.reduction.runtime.api.tasks

/** Persisted labels are part of the on-disk format. Events are the only writers of state. */
enum class WorkflowState(val wire: String) {
    Pending("待开始"), Ready("可派发"), Environment("等待环境"), Running("进行中"),
    Review("待验收"), Accepted("已验收"), Failed("失败"), Handoff("待补交接");

    companion object {
        fun decode(wire: String) = entries.single { it.wire == wire }
    }
}

enum class WorkflowEvent(
    val label: String, val target: WorkflowState, vararg val sources: WorkflowState
) {
    DependenciesMet("上游均已验收", WorkflowState.Ready, WorkflowState.Pending),
    DependenciesPending("等待上游验收", WorkflowState.Pending, WorkflowState.Ready),
    HandoffMissing("将缺项退回上游", WorkflowState.Handoff, WorkflowState.Ready, WorkflowState.Handoff),
    HandoffCompleted("收到交付版本和验收标准", WorkflowState.Pending, WorkflowState.Handoff),
    EnvironmentUnavailable("启动前环境不可用", WorkflowState.Environment, WorkflowState.Ready, WorkflowState.Running, WorkflowState.Failed, WorkflowState.Environment),
    UnsentReleased("确认未启动且环境就绪，重新检查依赖", WorkflowState.Pending, WorkflowState.Environment, WorkflowState.Running, WorkflowState.Failed, WorkflowState.Ready),
    Dispatch("显式派发，绑定编号", WorkflowState.Running, WorkflowState.Ready),
    Delivered("成功交付", WorkflowState.Review, WorkflowState.Running),
    ExecutionFailed("失败、中断、取消、超时或交付检查失败", WorkflowState.Failed, WorkflowState.Running),
    Approve("逐项独立验收通过，项目改动已合并", WorkflowState.Accepted, WorkflowState.Review),
    Reject("验收驳回", WorkflowState.Failed, WorkflowState.Review),
    Retry("显式重试，重新检查依赖", WorkflowState.Pending, WorkflowState.Failed);

    fun apply(state: WorkflowState): WorkflowState {
        require(state in sources) { "非法节点迁移：${state.wire} / $name" }
        return target
    }
}

enum class DispatchPhase(val wire: String) {
    Reserved("reserved"), Sending("sending"), Observed("observed"), NotSent("not_sent"), Archived("archived");
    companion object { fun decode(wire: String?) = entries.firstOrNull { it.wire == wire } }
}

enum class DispatchEvent(val label: String, val target: DispatchPhase, vararg val sources: DispatchPhase) {
    Send("准备调用主机", DispatchPhase.Sending, DispatchPhase.Reserved),
    Unconfirmed("回执未知，按原编号查询", DispatchPhase.Sending, DispatchPhase.Sending),
    Confirmed("主机已确认", DispatchPhase.Observed, DispatchPhase.Sending),
    NeverStarted("主机确认未启动或预约未发出", DispatchPhase.NotSent, DispatchPhase.Reserved, DispatchPhase.Sending, DispatchPhase.NotSent);

    fun apply(state: DispatchPhase): DispatchPhase {
        require(state in sources) { "非法派发迁移：${state.wire} / $name" }
        return target
    }
}

