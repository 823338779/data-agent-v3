package com.dataagent.persistence.entity;

import java.util.UUID;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

/** 修改集中的一个文件；序号保留编辑顺序，内容 null 与空字符串具有不同业务含义。 */
@Data
@EqualsAndHashCode(callSuper = false)
@TableName("git_file_change")
public class GitFileChangeEntity extends BaseEntity {
    @TableId(value = "file_id", type = IdType.AUTO)
    @EqualsAndHashCode.Exclude
    private Long fileChangeId;

    private String sessionId;
    private int fileSequence;
    @TableField("path")
    private String filePath;
    private String originalBlobSha;
    private String originalContent;
    private String currentContent;

    @Override
    @EqualsAndHashCode.Include
    public UUID getUserId() {
        return super.getUserId();
    }
}
