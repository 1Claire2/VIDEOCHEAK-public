package com.videocheak.user;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Repository;

@Repository
public class UserStore {
    private final UserMapper mapper;
    public UserStore(UserMapper mapper){this.mapper=mapper;}
    public record User(long id,String username,String displayName,String passwordHash,String role,String status,boolean mustChangePassword,long authVersion,int version,Instant createdAt,Instant updatedAt,Instant lastLoginAt) {
        public Map<String,Object> view(){Map<String,Object> m=new LinkedHashMap<>();m.put("id",String.valueOf(id));m.put("username",username);m.put("displayName",displayName);m.put("role",role);m.put("status",status);m.put("mustChangePassword",mustChangePassword);m.put("version",version);m.put("createdAt",createdAt);m.put("updatedAt",updatedAt);m.put("lastLoginAt",lastLoginAt);return m;}
    }
    private static User map(UserEntity e){return e==null?null:new User(e.id,e.username,e.displayName,e.passwordHash,e.role,e.status,Boolean.TRUE.equals(e.mustChangePassword),e.authVersion,e.version,e.createdAt,e.updatedAt,e.lastLoginAt);}
    public User byId(long id){return map(mapper.selectById(id));}
    public User byName(String name){return map(mapper.selectOne(Wrappers.<UserEntity>lambdaQuery().eq(UserEntity::getUsername,name)));}
    public User lock(long id){return map(mapper.lock(id));}
    public long insert(String username,String name,String hash,String role,boolean change){
        UserEntity e=new UserEntity();e.username=username;e.displayName=name;e.passwordHash=hash;e.role=role;e.status="ACTIVE";e.mustChangePassword=change;e.authVersion=0L;e.version=0;e.createdAt=Instant.now();e.updatedAt=e.createdAt;
        mapper.insert(e);return e.id;
    }
    public int updateName(long id,int version,String name){return mapper.updateName(id,version,name);}
    public int changePassword(long id,int version,String hash){return mapper.changePassword(id,version,hash);}
    public int updateRole(long id,int version,String role){return mapper.updateRole(id,version,role);}
    public int updateStatus(long id,int version,String status){return mapper.updateStatus(id,version,status);}
    public void lastLogin(long id){mapper.lastLogin(id);}
    public long count(){return mapper.selectCount(null);}
    public List<User> page(int offset,int limit,String username,String role,String status){return mapper.page(offset,limit,username,role,status).stream().map(UserStore::map).toList();}
    public long count(String username,String role,String status){return mapper.countFiltered(username,role,status);}
    public void incrementVersion(long id){mapper.incrementVersion(id);}
}
