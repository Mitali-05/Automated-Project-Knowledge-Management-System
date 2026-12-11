ALTER TABLE projects ALTER COLUMN created_by DROP NOT NULL;
ALTER TABLE projects DROP CONSTRAINT projects_created_by_fkey;
ALTER TABLE projects ADD CONSTRAINT projects_created_by_fkey
    FOREIGN KEY (created_by) REFERENCES users(id) ON DELETE SET NULL;
