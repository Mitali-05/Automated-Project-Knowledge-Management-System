package com.pkm.user;

import com.pkm.common.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JdbcTemplate db;

    public UserService(UserRepository userRepository, PasswordEncoder passwordEncoder, JdbcTemplate db) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.db = db;
    }

    @Transactional(readOnly = true)
    public UserDto get(Long userId) {
        return UserDto.from(load(userId));
    }

    @Transactional
    public UserDto updateProfile(Long userId, UpdateProfileRequest req) {
        User user = load(userId);
        user.setName(req.name().trim());
        return UserDto.from(userRepository.save(user));
    }

    @Transactional
    public void changePassword(Long userId, ChangePasswordRequest req) {
        User user = load(userId);
        if (!passwordEncoder.matches(req.currentPassword(), user.getPasswordHash())) {
            throw ApiException.badRequest("Current password is incorrect");
        }
        if (passwordEncoder.matches(req.newPassword(), user.getPasswordHash())) {
            throw ApiException.badRequest("New password must be different from the current one");
        }
        user.setPasswordHash(passwordEncoder.encode(req.newPassword()));
        userRepository.save(user);
    }

    private User load(Long userId) {
        return userRepository.findById(userId).orElseThrow(() -> ApiException.unauthorized("Authentication required"));
    }

    @Transactional
    public void deleteAccount(Long userId, String password) {
        if (db.queryForList("SELECT id FROM users WHERE id = ? FOR UPDATE", Long.class, userId).isEmpty()) {
            throw ApiException.unauthorized("Authentication required");
        }
        if (!passwordEncoder.matches(password, load(userId).getPasswordHash())) {
            throw ApiException.badRequest("Current password is incorrect");
        }

        // Serialize deletion with role changes on memberships the account already holds.
        db.queryForList("SELECT id FROM organization_members WHERE user_id = ? ORDER BY id FOR UPDATE",
                Long.class, userId);
        db.queryForList("SELECT id FROM project_members WHERE user_id = ? ORDER BY id FOR UPDATE",
                Long.class, userId);
        var ownedOrganizations = db.queryForList("""
                SELECT o.name FROM organizations o JOIN organization_members m ON m.org_id = o.id
                WHERE m.user_id = ? AND m.role = 'owner' AND o.type = 'TEAM'
                ORDER BY o.id
                """, String.class, userId);
        if (!ownedOrganizations.isEmpty()) {
            throw ApiException.conflict("Transfer ownership of your team organizations before deleting your account. First: "
                    + ownedOrganizations.getFirst() + ".");
        }
        var ownedProjects = db.queryForList("""
                SELECT p.name FROM projects p JOIN project_members m ON m.project_id = p.id
                JOIN organizations o ON o.id = p.org_id
                WHERE m.user_id = ? AND m.role = 'owner' AND o.personal_user_id IS DISTINCT FROM ?
                ORDER BY p.id
                """, String.class, userId, userId);
        if (!ownedProjects.isEmpty()) {
            throw ApiException.conflict("Transfer ownership of your shared projects before deleting your account. First: "
                    + ownedProjects.getFirst() + ".");
        }
        var jiraProjects = db.queryForList("""
                SELECT p.name FROM jira_connections j JOIN projects p ON p.id = j.project_id
                JOIN organizations o ON o.id = p.org_id
                WHERE j.connected_by = ? AND o.personal_user_id IS DISTINCT FROM ?
                ORDER BY p.id FOR UPDATE OF j
                """, String.class, userId, userId);
        if (!jiraProjects.isEmpty()) {
            throw ApiException.conflict("Disconnect Jira from your shared projects before deleting your account. First: "
                    + jiraProjects.getFirst() + ".");
        }

        db.update("""
                DELETE FROM projects WHERE org_id IN
                (SELECT id FROM organizations WHERE personal_user_id = ? AND type = 'PERSONAL')
                """, userId);
        db.update("DELETE FROM users WHERE id = ?", userId);
    }
}
