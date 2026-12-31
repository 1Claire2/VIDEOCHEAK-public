package com.videocheak.user;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;

@TableName("sys_user")
public class UserEntity {
    @TableId(type=IdType.AUTO) public Long id;
    public String username;
    public String displayName;
    public String passwordHash;
    public String role;
    public String status;
    public Boolean mustChangePassword;
    public Long authVersion;
    public Integer version;
    public Instant createdAt;
    public Instant updatedAt;
    public Instant lastLoginAt;
    public String getUsername(){return username;}
}
