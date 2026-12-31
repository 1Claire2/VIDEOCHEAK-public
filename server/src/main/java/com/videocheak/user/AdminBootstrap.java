package com.videocheak.user;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

@Component
public class AdminBootstrap implements ApplicationRunner {
    private final UserStore users; private final PasswordEncoder encoder; private final UserService service;
    public AdminBootstrap(UserStore users,PasswordEncoder encoder,UserService service){this.users=users;this.encoder=encoder;this.service=service;}
    @Override @org.springframework.transaction.annotation.Transactional public void run(ApplicationArguments args){
        String name=System.getenv("BOOTSTRAP_ADMIN_USERNAME"),password=System.getenv("BOOTSTRAP_ADMIN_PASSWORD");
        if(name==null || password==null) return;
        name=Fields.username(name);Fields.password(password);
        if(users.byName(name)==null){try{long id=users.insert(name,"管理员",encoder.encode(password),"ADMIN",true);service.audit(null,id,"ADMIN_BOOTSTRAPPED","SUCCESS",null);}catch(org.springframework.dao.DuplicateKeyException ignored){}}
    }
}
