package com.metricplatform.runtimeimpl.persistence.entity;

import java.util.UUID;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/** 修改集中的一个文件；序号保留编辑顺序，内容 null 与空字符串具有不同业务含义。 */
@Data
@TableName("git_file_change")
public class GitFileChangeEntity {
    private UUID userId;

    private String sessionId;
    private int fileSequence;
    private String path;
    private String originalBlobSha;
    private String originalContent;
    private String currentContent;
}
