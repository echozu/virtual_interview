CREATE DATABASE virtual_interview_db;
USE virtual_interview_db;
create table analysis_reports
(
    id                           bigint unsigned auto_increment comment '报告唯一ID'
        primary key,
    session_id                   varchar(255)                        not null comment '对应的面试会话ID',
    generated_at                 timestamp default CURRENT_TIMESTAMP not null comment '报告生成时间',
    overall_summary              text                                null comment '总体表现概述',
    score_professional_knowledge decimal(5, 2)                       null comment '核心能力-专业知识水平得分',
    score_skill_match            decimal(5, 2)                       null comment '核心能力-技能匹配度得分',
    score_verbal_expression      decimal(5, 2)                       null comment '核心能力-语言表达能力得分',
    score_logical_thinking       decimal(5, 2)                       null comment '核心能力-逻辑思维能力得分',
    score_innovation             decimal(5, 2)                       null comment '核心能力-创新能力得分',
    score_stress_resistance      decimal(5, 2)                       null comment '核心能力-应变抗压能力得分',
    behavioral_analysis          text                                null comment '面试行为表现分析总结',
    behavioral_suggestions       text                                null comment '面试行为表现改进建议',
    tension_curve_data           json                                null comment '紧张度曲线数据（JSON），如：[{"time": "01:30", "value": 20}]',
    overall_suggestions          text                                null comment '综合建议',
    filler_word_usage            text                                null comment '口头禅/填充词使用频率{"嗯": 10, "那个": 5}''',
    eye_contact_percentage       text                                null comment '眼神交流（注视摄像头）分析得分，【以问题为界限，如：问题1-眼神飘忽不定：0.3 问题2：正视镜头:0.8】',
    constraint session_id
        unique (session_id)
)
    comment '存储详细的面试后分析报告';

create index idx_session_id
    on analysis_reports (session_id);

create table career_assessments
(
    id                        bigint unsigned auto_increment comment '评测报告唯一ID'
        primary key,
    user_id                   bigint unsigned                     not null comment '所属用户ID',
    total_interviews_analyzed int                                 not null comment '本次评测所分析的面试总次数',
    average_overall_score     decimal(5, 2)                       null comment '所有面试的平均综合分',
    competency_radar_data     json                                null comment '核心能力雷达图数据，格式: {"professional_knowledge": 88.5, ...}',
    strengths_summary         text                                null comment 'AI分析-综合优势总结',
    improvement_summary       text                                null comment 'AI分析-待改进领域总结',
    behavioral_habits_summary text                                null comment 'AI分析-行为习惯总结',
    career_suggestions        text                                null comment 'AI分析-职业发展建议',
    suitable_positions        text                                null comment 'AI分析-推荐岗位方向',
    created_at                timestamp default CURRENT_TIMESTAMP not null comment '报告生成时间',
    updated_at                timestamp default CURRENT_TIMESTAMP not null on update CURRENT_TIMESTAMP comment '报告更新时间',
    position_fit_analysis     text                                null comment 'AI分析-岗位匹配度深度分析',
    constraint uk_user_id
        unique (user_id) comment '一个用户通常只需要一份最新的评测报告'
)
    comment '用户的综合职业能力评测报告表' collate = utf8mb4_general_ci;

create table channel_topics
(
    channel_id bigint unsigned not null comment '频道ID',
    topic_id   int unsigned    not null comment '知识点ID',
    primary key (channel_id, topic_id) comment '联合主键，防止重复关联'
)
    comment '频道与知识点的关联表';

create index idx_topic_id
    on channel_topics (topic_id)
    comment '为知识点ID创建索引，方便反向查询';

create table experience_comments
(
    id                bigint unsigned auto_increment comment '评论唯一ID'
        primary key,
    post_id           bigint unsigned                     not null comment '关联的面经ID (逻辑关联 experience_posts.id)',
    user_id           bigint unsigned                     not null comment '评论者ID (逻辑关联 users.id)',
    parent_comment_id bigint unsigned                     null comment '父评论ID (逻辑自关联 experience_comments.id)',
    content           text                                not null comment '评论内容',
    created_at        timestamp default CURRENT_TIMESTAMP not null comment '创建时间',
    updated_at        timestamp default CURRENT_TIMESTAMP not null on update CURRENT_TIMESTAMP comment '更新时间'
)
    comment '面经评论表' collate = utf8mb4_general_ci
                         row_format = DYNAMIC;

create index idx_post_id_created_at
    on experience_comments (post_id, created_at)
    comment '快速查找某篇文章下的评论';

create table experience_interactions
(
    id               bigint unsigned auto_increment
        primary key,
    user_id          bigint unsigned                     not null comment '用户ID (逻辑关联 users.id)',
    post_id          bigint unsigned                     not null comment '面经ID (逻辑关联 experience_posts.id)',
    interaction_type enum ('LIKE', 'COLLECT')            not null comment '互动类型 (LIKE:点赞, COLLECT:收藏)',
    created_at       timestamp default CURRENT_TIMESTAMP not null comment '互动时间'
)
    comment '用户对文章的互动记录(点赞、收藏)' collate = utf8mb4_general_ci
                                              row_format = DYNAMIC;

create table experience_posts
(
    id                     bigint unsigned auto_increment comment '面经唯一ID'
        primary key,
    user_id                bigint unsigned                                      not null comment '作者的用户ID (逻辑关联 users.id)',
    session_id             varchar(255)                                         not null comment '关联的面试会话ID (逻辑关联 interview_sessions.id)',
    title                  varchar(255)                                         not null comment '面经标题',
    content                mediumtext                                           not null comment '用户撰写的复盘内容 (支持富文本)',
    visibility             enum ('PUBLIC', 'PRIVATE') default 'PUBLIC'          not null comment '可见性 (PUBLIC:公开, PRIVATE:私有)',
    is_anonymous           tinyint(1)                 default 0                 not null comment '是否匿名发布 (0:否, 1:是)',
    status                 varchar(255)               default 'PUBLISHED'       not null comment '状态 (PUBLISHED:已发布, UNDER_REVIEW:审核中, HIDDEN:已隐藏)',
    is_featured            tinyint(1)                 default 0                 not null comment '是否为精华帖 (0:否, 1:是)',
    views_count            int unsigned               default '0'               not null comment '浏览量',
    likes_count            int unsigned               default '0'               not null comment '点赞数',
    comments_count         int unsigned               default '0'               not null comment '评论数',
    collections_count      int unsigned               default '0'               not null comment '收藏数',
    shared_report_elements json                                                 null comment '选择性分享的报告元素, 如: {"show_radar": true, "show_score": false}',
    tags                   text                                                 null comment '标签列表：["标签1","标签2"]',
    experience_url         varchar(255)                                         null comment '面经的封面链接',
    created_at             timestamp                  default CURRENT_TIMESTAMP not null comment '创建时间',
    updated_at             timestamp                  default CURRENT_TIMESTAMP not null on update CURRENT_TIMESTAMP comment '更新时间'
)
    comment '面经分享主表' collate = utf8mb4_general_ci
                           row_format = DYNAMIC;

create index idx_status_visibility_counts
    on experience_posts (status, visibility, likes_count, comments_count)
    comment '用于排序和筛选';

create index idx_user_id
    on experience_posts (user_id);

create table interview_analysis_chunk
(
    id                        varchar(255)                        not null comment '主键ID'
        primary key,
    session_id                varchar(255)                        not null comment '所属面试会话ID，关联 interview_sessions.id',
    dialogue_id               varchar(255)                        null comment '关联的对话记录ID，用于标明此时属于哪一轮问答[后续根据时间逻辑自己添加]',
    start_time_seconds        int unsigned                        null comment '该分析片段在面试中的开始时间（秒）[后续根据session的时间和这个的时间去填充】',
    end_time_seconds          int unsigned                        null comment '该分析片段在面试中的结束时间（秒）[同start_time】',
    python_analysis_report    json                                null comment 'Python服务返回的该时间段的完整JSON报告',
    iflytek_expression_report json                                null comment '讯飞API返回的表情分析结果JSON报告',
    ai_feedback_report        json                                null comment '经由ai生成的完整反馈JSON报告',
    created_at                timestamp default CURRENT_TIMESTAMP not null comment '记录创建时间',
    updated_at                timestamp default CURRENT_TIMESTAMP not null on update CURRENT_TIMESTAMP comment '记录更新时间'
)
    comment '存储面试过程中每30秒一次的详细行为分析数据块' collate = utf8mb4_general_ci;

create index idx_dialogue_id
    on interview_analysis_chunk (dialogue_id);

create index idx_session_id_start_time
    on interview_analysis_chunk (session_id, start_time_seconds);

create table interview_channels
(
    id                 bigint unsigned auto_increment comment '频道唯一ID'
        primary key,
    creator_id         bigint unsigned                       null comment '创建者ID（NULL表示为官方公开频道）',
    title              varchar(100)                          not null comment '频道标题',
    description        text                                  null comment '频道描述',
    major              varchar(100)                          null comment '专业方向',
    job_type           varchar(20) default '不限'            not null comment '工作类型(''校招'',''社招'',''实习'',''兼职'',''不限'')',
    target_position    varchar(100)                          null comment '应聘岗位(如后端）',
    interviewer_style  varchar(20) default '随机'            not null comment '面试官风格(''温和'',''严肃'',''技术型'',''压力面'',''行为面'',''随机'',''自定义'')',
    target_company     varchar(100)                          null comment '应聘公司',
    interview_mode     varchar(20) default '一对一'          not null comment '面试形式(''一对一'', ''群面'', ''多对一'')',
    estimated_duration int                                   null comment '预计面试时长（分钟）',
    visibility         varchar(20) default '私有'            not null comment '可见性(''公开'',''审核中‘, ''私有'',''已拒绝'')-用户创建频道时为私有，选择公开则通过管理员审核，审核完为公开状态',
    is_deleted         tinyint(1)  default 0                 not null comment '是否被删除（软删除）',
    created_at         timestamp   default CURRENT_TIMESTAMP not null comment '创建时间',
    image_url          varchar(255)                          null comment '频道封面URL',
    updated_at         timestamp   default CURRENT_TIMESTAMP not null on update CURRENT_TIMESTAMP comment '更新时间',
    usage_count        int         default 0                 null comment '频道使用次数-表示受欢迎程度，可以根据这个排序'
)
    comment '存储面试的配置模板，即“频道”';

create index idx_creator_id
    on interview_channels (creator_id);

create table interview_dialogue
(
    id              bigint unsigned auto_increment comment '对话记录ID'
        primary key,
    session_id      varchar(255)                        not null comment '所属面试会话ID',
    sequence        int unsigned                        not null comment '对话顺序（如1、2、3）',
    ai_message      text                                null comment 'ai提问的问题或回答（因为用户可能会问面试官问题）',
    user_message    text                                null comment '用户回答的内容或提问的问题',
    timestamp       datetime(3)                         not null comment '消息时间戳（精确到毫秒）',
    turn_analysis   text                                null comment '该轮对话的分析(如：用户在回答这道题时，包含：1.眼神分析 2.情绪分析 3.回答与正确内容的分析【眼神飘忽不定,答案不尽人意....】)',
    turn_score      int                                 null comment '改论对话的分数（0-100）',
    turn_suggestion text                                null comment '该论对话的建议',
    phase           varchar(20)                         null comment '面试状态',
        created_at      timestamp default CURRENT_TIMESTAMP not null comment '创建时间',
    updated_at      timestamp default CURRENT_TIMESTAMP not null comment '更新时间'
)
    comment '存储面试过程中的每一轮对话及初步分析';

create index idx_session_id
    on interview_dialogue (session_id);

create table interview_generated_reports
(
    id          bigint unsigned auto_increment comment '报告的自增主键ID'
        primary key,
    session_id  varchar(255)                        not null comment '对应的面试会话ID，逻辑外键',
    user_id     bigint unsigned                     not null comment '所属用户ID，用于快速查询',
    report_data json                                not null comment '完整的报告DTO序列化后的JSON数据',
    created_at  timestamp default CURRENT_TIMESTAMP not null comment '记录创建时间',
    updated_at  timestamp default CURRENT_TIMESTAMP not null on update CURRENT_TIMESTAMP comment '记录更新时间'
)
    comment '存储已生成的完整面试分析报告' collate = utf8mb4_general_ci;

create index idx_user_id
    on interview_generated_reports (user_id)
    comment '为根据用户查询报告创建索引';
create table interview_sessions
(
    id               varchar(255)                          not null comment '会话唯一ID'
        primary key,
    user_id          bigint unsigned                       not null comment '参与面试的用户ID',
    channel_id       bigint unsigned                       null comment '使用的面试频道ID（可为空，表示快速开始）',
    resume_id        bigint unsigned                       not null comment '本次面试使用的简历ID',
    status           varchar(20) default '准备中'          not null comment '面试状态(''准备中'', ''进行中'', ''已完成'', ''已取消'')',
    started_at       timestamp                             null comment '面试开始时间',
    ended_at         timestamp                             null comment '面试结束时间',
    feedback_mode    varchar(20) default '''实时反馈'''    not null comment '反馈模式(''实时反馈'', ''模拟面试'')',
    overall_score    decimal(5, 2)                         null comment '面试综合得分',
    created_at       timestamp   default CURRENT_TIMESTAMP not null comment '创建时间',
    updated_at       timestamp   default CURRENT_TIMESTAMP not null comment '更新时间',
    overall_analysis text                                  null comment '此场面试的整体分析[结合了每一轮的分析]',
    phase            varchar(20)                           null comment '面试过程的状态'
)
    comment '记录每一次具体的面试实例';

create index idx_channel_id
    on interview_sessions (channel_id);

create index idx_resume_id
    on interview_sessions (resume_id);

create index idx_user_id
    on interview_sessions (user_id);


create table knowledge_base_questions
(
    id               bigint unsigned auto_increment comment '问题唯一ID'
        primary key,
    question_text    text                                  not null comment '问题题干',
    answer_guideline text                                  null comment '参考答案或得分要点（AI评分关键依据）',
    difficulty       varchar(20) default '中等'            not null comment '难度等级(''简单'', ''中等'', ''困难'')',
    topics           json                                  null comment '关联的知识点/主题（数组），如：["计算机网络", "TCP/IP"]',
    positions        json                                  null comment '适用的岗位（数组），如：["后端工程师", "网络工程师"]',
    job_types        json                                  null comment '适用的工作类型（数组），如：["校招", "社招"]',
    styles           json                                  null comment '适用的面试官风格（数组），如：["技术型", "压力面"]',
    companies        json                                  null comment '关联的公司（数组），如：["腾讯", "阿里巴巴"]',
    status           varchar(20) default '已发布'          not null comment '问题状态(''草稿'', ''审核中'', ''已发布'', ''已归档'')',
    creator_id       bigint unsigned                       null comment '问题创建者ID',
    created_at       timestamp   default CURRENT_TIMESTAMP not null comment '创建时间',
    updated_at       timestamp   default CURRENT_TIMESTAMP not null on update CURRENT_TIMESTAMP comment '更新时间'
)
    comment '知识库-单表JSON实现';

create index idx_difficulty
    on knowledge_base_questions (difficulty);

create index idx_status
    on knowledge_base_questions (status);

create table learning_resources_topics
(
    id          int unsigned auto_increment comment '知识点唯一ID'
        primary key,
    name        varchar(100) not null comment '知识点名称 (如: Java并发, Redis持久化, Vue3响应式原理)',
    description text         null comment '知识点简要描述',
    category    varchar(50)  null comment '知识点分类 (如: 后端技术, 前端技术, 数据库, 软技能)',
    constraint uq_topic_name
        unique (name)
)
    comment '学习资源的知识点/主题库' collate = utf8mb4_general_ci;

create table learning_resources
(
    id            bigint unsigned auto_increment comment '资源唯一ID'
        primary key,
    topic_id      int unsigned                           not null comment '关联的知识点ID',
    title         varchar(255)                           not null comment '资源标题',
    description   text                                   null comment '资源描述',
    url           varchar(512)                           not null comment '资源链接',
    resource_type varchar(255) default 'ARTICLE'         not null comment '资源类型(文章,视频,课程,书籍)(''ARTICLE'', ''VIDEO'', ''COURSE'', ''BOOK'')',
    difficulty    varchar(255) default 'BEGINNER'        not null comment '难度等级((''BEGINNER'', ''INTERMEDIATE'', ''ADVANCED''))',
    created_at    timestamp    default CURRENT_TIMESTAMP not null comment '创建时间',
    constraint learning_resources_ibfk_1
        foreign key (topic_id) references learning_resources_topics (id)
)
    comment '用于个性化推荐的学习资源库' collate = utf8mb4_general_ci;

create table interview_learning_recommendations
(
    id                    bigint unsigned auto_increment comment '推荐记录唯一ID'
        primary key,
    session_id            varchar(255)                        not null comment '关联的面试会话ID',
    resource_id           bigint unsigned                     not null comment '推荐的学习资源ID',
    recommendation_reason text                                not null comment '推荐理由 (由AI生成，解释为何推荐此资源)',
    step_number           int unsigned                        not null comment '推荐学习步骤/优先级',
    created_at            timestamp default CURRENT_TIMESTAMP not null comment '创建时间',
    constraint fk_resource_id
        foreign key (resource_id) references learning_resources (id),
    constraint fk_session_id
        foreign key (session_id) references interview_sessions (id)
)
    comment '存储每次面试后的个性化学习推荐';

create index idx_session_id
    on interview_learning_recommendations (session_id);

create index idx_topic_id
    on learning_resources (topic_id);

create table resume
(
    id          bigint auto_increment comment '简历主键ID (自增)'
        primary key,
    user_id     bigint                                   not null comment '所属用户ID (逻辑关联，无外键约束)',
    title       varchar(255)                             null comment '简历标题 (来自basicInfo.title)',
    cover       varchar(512)                             null comment '简历封面图URL (来自basicInfo.cover)',
    tag         varchar(255)                             null comment '简历标签 (来自basicInfo.tag)',
    avatar      varchar(512)                             null comment '用户头像URL (来自basicInfo.avatar)',
    create_time datetime(3) default CURRENT_TIMESTAMP(3) not null comment '创建时间',
    update_time datetime(3) default CURRENT_TIMESTAMP(3) not null on update CURRENT_TIMESTAMP(3) comment '最后更新时间'
)
    comment '简历主表' row_format = DYNAMIC;

create index idx_user_id
    on resume (user_id)
    comment '为根据用户查询简历创建索引';

create table resume_module
(
    id          bigint auto_increment comment '模块主键ID (自增)'
        primary key,
    resume_id   bigint                                   not null comment '所属简历ID (逻辑关联，无外键约束)',
    parent_id   bigint      default 0                    not null comment '父模块ID (0表示顶层模块，用于项目经历等层级关系)',
    module_type varchar(30)                              not null comment '模块类型 (例如: BASIC_INFO, EDUCATION, PROJECT等)',
    sort        int         default 0                    not null comment '模块排序值 (在同一父模块下的显示顺序)',
    item_key    varchar(100)                             null comment '基础信息的“键” (如: 姓名, 期望岗位)',
    item_value  varchar(255)                             null comment '基础信息的“值” (如: 张同学, 全栈开发)',
    title       varchar(255)                             null comment '模块标题 (如: 教育经历)',
    subject     varchar(255)                             null comment '主体名称 (如: 学校名, 项目名)',
    major       varchar(255)                             null comment '专业或角色 (如: 软件工程, 全栈开发)',
    from_date   varchar(20)                              null comment '开始日期 (格式由前端定，如 2021/09/01)',
    to_date     varchar(20)                              null comment '结束日期 (格式由前端定，如 2025/07/01)',
    to_now      tinyint(1)  default 0                    null comment '是否至今',
    content     text                                     null comment '详细描述内容 (支持Markdown/HTML)',
    is_appear   tinyint(1)  default 1                    null comment '是否在简历中显示',
    create_time datetime(3) default CURRENT_TIMESTAMP(3) not null comment '创建时间',
    update_time datetime(3) default CURRENT_TIMESTAMP(3) not null on update CURRENT_TIMESTAMP(3) comment '最后更新时间'
)
    comment '简历模块表' row_format = DYNAMIC;

create index idx_resume_id_parent_id
    on resume_module (resume_id, parent_id)
    comment '高效查询简历下所有模块的核心索引';

create table topics
(
    id   int unsigned auto_increment comment '知识点唯一ID'
        primary key,
    name varchar(100) not null comment '知识点名称',
    constraint uk_name
        unique (name) comment '知识点名称必须唯一'
)
    comment '知识点字典表';

create table user_learning_plan
(
    id               bigint unsigned auto_increment
        primary key,
    user_id          bigint unsigned                       not null comment '用户ID',
    resource_id      bigint unsigned                       not null comment '学习资源ID',
    source_report_id bigint unsigned                       null comment '来源的分析报告ID（可选）',
    status           varchar(20) default '待完成'          not null comment '任务完成状态(''待完成'', ''进行中'', ''已完成'')',
    added_at         timestamp   default CURRENT_TIMESTAMP not null comment '添加时间',
    completed_at     timestamp                             null comment '完成时间'
)
    comment '用户的综合个性化学习任务清单';

create index idx_resource_id
    on user_learning_plan (resource_id);

create index idx_user_id
    on user_learning_plan (user_id);

create table users
(
    id         bigint unsigned auto_increment comment '用户唯一ID'
        primary key,
    username   varchar(50)                            not null comment '用户名（用于登录）',
    password   varchar(255)                           not null comment '哈希后的密码',
    email      varchar(100)                           not null comment '邮箱（用于注册和通知）',
    nickname   varchar(50)                            null comment '用户昵称',
    avatar_url varchar(255)                           null comment '用户头像URL',
    created_at timestamp    default CURRENT_TIMESTAMP not null comment '创建时间',
    updated_at timestamp    default CURRENT_TIMESTAMP not null on update CURRENT_TIMESTAMP comment '更新时间',
    role       varchar(256) default 'user'            not null comment '用户角色：user/admin/ban',
    points     int          default 200               null comment '用户的总积分-注册赠送200积分，面试一次消耗10积分，每天登录赠送100积分',
    profile    text                                   null comment '用户简介',
    constraint email
        unique (email),
    constraint username
        unique (username)
)
    comment '存储平台的用户基本信息';

create table chats
(
    chat_id       varchar(36)                         not null comment '会话的唯一标识符，主键。推荐使用UUID格式，以保证全局唯一性。'
        primary key,
    user_id       bigint unsigned                     not null comment '外键，关联到用户表(users)的主键ID，用于标识该会话属于哪个用户。',
    title         varchar(255)                        not null comment '会话的标题，方便用户识别，此标题用户可以修改。',
    system_prompt text                                null comment '系统级提示(System Prompt)，用于设定AI在该会话中的角色、背景或行为准则。',
    created_at    timestamp default CURRENT_TIMESTAMP not null comment '会话的创建时间，在插入记录时默认为当前服务器时间。',
    updated_at    timestamp default CURRENT_TIMESTAMP not null on update CURRENT_TIMESTAMP comment '会话的最后更新时间。每当记录更新时，会自动更新为当前时间戳。主要用于会话列表的排序。',
    is_deleted    int       default 0                 null comment '软删除标记,0表示为删除',
    constraint chats_ibfk_1
        foreign key (user_id) references users (id)
            on delete cascade
)
    comment '聊天会话表' collate = utf8mb4_general_ci;

create index idx_userId_updated_at
    on chats (user_id asc, updated_at desc);

create table chats_messages
(
    id         bigint auto_increment comment '消息的唯一ID，设为自增主键。'
        primary key,
    chat_id    varchar(36)                         not null comment '外键，关联到会话表(chats)的chatId，用于标识该消息属于哪个会话。',
    role       varchar(20)                         not null comment '消息发送者的角色，例如 ''user'' (用户) 或 ''assistant''。',
    content    longtext                            not null comment '消息的具体文本内容。',
    created_at timestamp default CURRENT_TIMESTAMP not null comment '消息的创建时间，在插入记录时默认为当前服务器时间。',
    constraint chats_messages_ibfk_1
        foreign key (chat_id) references chats (chat_id)
            on update cascade on delete cascade
)
    comment '存储每个会话中的具体聊天记录' collate = utf8mb4_general_ci;

create index idx_chatId_created_at
    on chats_messages (chat_id, created_at);

