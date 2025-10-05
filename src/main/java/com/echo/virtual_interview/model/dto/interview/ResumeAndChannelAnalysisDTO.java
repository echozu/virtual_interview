package com.echo.virtual_interview.model.dto.interview;

import lombok.Data;
import java.util.List;

/**
 * AI处理后的简历和频道信息分析报告
 * 包含与职位高度相关的核心信息，用于辅助AI生成高质量面试问题
 */
@Data
public class ResumeAndChannelAnalysisDTO {

    /**
     * 简历核心信息摘要（已过滤与职位无关内容）
     */
    private ResumeSummary resumeSummary;

    /**
     * 频道（面试配置）核心信息摘要
     */
    private ChannelSummary channelSummary;

    /**
     * 简历与职位的匹配分析（帮助AI聚焦提问重点）
     */
    private MatchAnalysis matchAnalysis;

    /**
     * 简历核心信息摘要
     */
    @Data
    public static class ResumeSummary {
        // 候选人基本信息（仅保留与职位相关的）
        private String candidateName;
        private String targetPosition; // 候选人期望岗位
        
        // 核心技能列表（按与职位相关性排序）
        private List<Skill> coreSkills;
        
        // 相关工作经历（仅保留与职位要求匹配的）
        private List<WorkExperience> relevantWorkExperiences;
        
        // 重点项目经验（按与职位相关性排序）
        private List<ProjectExperience> keyProjects;
        
        // 教育背景（仅保留最高学历或与职位相关的）
        private EducationBackground educationBackground;
    }

    /**
     * 技能信息
     */
    @Data
    public static class Skill {
        private String skillName; // 技能名称
        private String proficiency; // 熟练程度（熟练/良好/一般）
        private Integer yearsOfExperience; // 经验年限
        private String supportingEvidence; // 证明依据（来自简历的具体描述）
        private boolean isMatchPosition; // 是否匹配职位要求
    }

    /**
     * 工作经历
     */
    @Data
    public static class WorkExperience {
        private String companyName;
        private String position;
        private String period; // 任职时间
        private List<String> keyResponsibilities; // 核心职责
        private List<String> achievements; // 主要成就
        private List<String> relevantSkillsUsed; // 使用的相关技能
        private String matchReason; // 与当前职位的匹配原因
    }

    /**
     * 项目经验
     */
    @Data
    public static class ProjectExperience {
        private String projectName;
        private String period; // 项目时间
        private String role; // 担任角色
        private String description; // 项目描述
        private List<String> technicalStack; // 技术栈
        private List<String> keyChallenges; // 解决的关键挑战
        private List<String> achievements; // 项目成果
        private String relevanceToPosition; // 与职位的相关性说明
    }

    /**
     * 教育背景
     */
    @Data
    public static class EducationBackground {
        private String schoolName;
        private String major;
        private String degree;
        private String period;
        private boolean isRelevant; // 是否与职位相关
    }

    /**
     * 频道（面试配置）核心信息摘要
     */
    @Data
    public static class ChannelSummary {
        private String targetCompany; // 目标公司
        private String companyBusiness; // 公司核心业务
        private String targetPosition; // 目标职位
        private List<String> positionResponsibilities; // 职位核心职责
        private List<String> requiredSkills; // 必备技能（按重要性排序）
        private List<String> preferredSkills; // 加分技能
        private String interviewFocus; // 面试重点方向
        private String interviewerStyle; // 面试官风格
        private Integer estimatedDuration; // 预计时长
    }

    /**
     * 简历与职位的匹配分析
     */
    @Data
    public static class MatchAnalysis {
        private List<String> strongMatches; // 强匹配点（必须重点考察）
        private List<String> weakMatches; // 弱匹配点（需要深入了解）
        private List<String> missingPoints; // 缺失点（需要确认候选人是否具备学习能力）
        private List<String> suggestedQuestionAreas; // 建议提问领域（按优先级排序）
    }
}
    