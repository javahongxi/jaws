package org.hongxi.jaws.sample.qos;

import org.hongxi.jaws.sample.api.DemoService;
import org.hongxi.jaws.sample.api.model.Contacts;
import org.hongxi.jaws.sample.api.model.User;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Trivial {@link DemoService} implementation for the QoS demo. The business
 * behaviour is irrelevant here — the point is that a service is really exported
 * so the {@code exported}/{@code online}/{@code offline} commands have something
 * to report and toggle.
 */
public class DemoServiceImpl implements DemoService {

    @Override
    public String hello(String name) {
        return "Hello, " + name;
    }

    @Override
    public User rename(User user, String name) {
        user.setName(name);
        return user;
    }

    @Override
    public List<User> getUsers() {
        List<User> users = new ArrayList<>();
        users.add(new User("lily", 24));
        users.add(new User("lucy", 25));
        return users;
    }

    @Override
    public Map<String, User> map(List<User> users) {
        Map<String, User> map = new HashMap<>();
        users.forEach(e -> map.put(e.getName(), e));
        return map;
    }

    @Override
    public void save(Contacts contacts) {
        System.out.println("[qos-demo] save contacts: " + contacts);
    }

    @Override
    public int save(List<Contacts> contactsList) {
        return contactsList.size();
    }

    @Override
    public CompletableFuture<String> helloAsync(String name) {
        return CompletableFuture.completedFuture("Hello async, " + name);
    }

    @Override
    public CompletableFuture<User> getUserAsync(String name) {
        return CompletableFuture.completedFuture(new User(name, 30));
    }
}
