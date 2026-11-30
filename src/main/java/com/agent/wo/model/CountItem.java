package com.agent.wo.model;

/**
 * 分组统计结果项：name 为分组名（状态名 / 优先级），cnt 为数量。
 */
public class CountItem {

    private String name;
    private Long cnt;

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public Long getCnt() { return cnt; }
    public void setCnt(Long cnt) { this.cnt = cnt; }
}
