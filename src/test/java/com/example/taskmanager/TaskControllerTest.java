package com.example.taskmanager;

import com.example.taskmanager.dto.TaskCreateDto;
import com.example.taskmanager.dto.TaskDto;
import com.example.taskmanager.model.Task;
import com.example.taskmanager.repository.TaskRepository;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.format.DateTimeFormatter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
@EmbeddedKafka(partitions = 1)
@TestPropertySource(properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "rate-limit.enabled=false"
})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TaskControllerTest extends AbstractIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private TaskRepository taskRepository;

    private Long id;

    @BeforeAll
    void setup() {
        taskRepository.deleteAll();
    }

    @Test
    @Order(1)
    void testCreateTask() throws Exception {
        TaskCreateDto taskCreateDto = new TaskCreateDto("Test Title", "Test Description", true);

        mockMvc.perform(post("/api/v1/tasks")
                        .with(jwt().jwt(j -> j.subject("user1").claim("preferred_username", "user1").claim("tenant_id", "tenant-test")).authorities(new SimpleGrantedAuthority("ROLE_USER")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(taskCreateDto)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.title").value("Test Title"))
                .andExpect(jsonPath("$.owner").value("user1"));
    }

    @Test
    @Order(2)
    void testGetTask() throws Exception {
        TaskCreateDto createDto = new TaskCreateDto("Fetch Title", "Fetch Description", false);

        MvcResult createResult = mockMvc.perform(post("/api/v1/tasks")
                        .with(jwt().jwt(j -> j.subject("user1").claim("preferred_username", "user1").claim("tenant_id", "tenant-test")).authorities(new SimpleGrantedAuthority("ROLE_USER")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(createDto)))
                .andExpect(status().isCreated())
                .andReturn();

        TaskDto createdTask = jsonMapper.readValue(createResult.getResponse().getContentAsString(), TaskDto.class);
        id = createdTask.getId();

        MvcResult result = mockMvc.perform(get("/api/v1/tasks/" + id)
                        .with(jwt().jwt(j -> j.subject("user1").claim("preferred_username", "user1").claim("tenant_id", "tenant-test")).authorities(new SimpleGrantedAuthority("ROLE_USER"))))
                .andExpect(status().isOk())
                .andReturn();

        TaskDto responseTask = jsonMapper.readValue(result.getResponse().getContentAsString(), TaskDto.class);

        assertNotNull(responseTask.getId());
        assertEquals("Fetch Title", responseTask.getTitle());
        assertEquals("user1", responseTask.getOwner());
    }

    @Test
    @Order(3)
    void testUpdateTask() throws Exception {
        TaskCreateDto taskCreateDto = new TaskCreateDto("Modified Title", "Modified Description", true);

        MvcResult result = mockMvc
                .perform(put("/api/v1/tasks/" + id)
                        .with(jwt().jwt(j -> j.subject("user1").claim("preferred_username", "user1").claim("tenant_id", "tenant-test")).authorities(new SimpleGrantedAuthority("ROLE_USER")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(taskCreateDto)))
                .andExpect(status().isOk())
                .andReturn();

        TaskDto responseTask = jsonMapper.readValue(result.getResponse().getContentAsString(), TaskDto.class);

        assertEquals(responseTask.getId(), id);
        assertEquals("Modified Title", responseTask.getTitle());

        // The response is the stored row (read from the database, not the cache): the bumped version and
        // the update time at the database's precision.
        Task stored = taskRepository.findById(id).orElseThrow();
        assertEquals(stored.getVersion(), responseTask.getVersion());
        assertEquals(DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(stored.getUpdatedAt()), responseTask.getUpdatedAt());
        assertEquals(DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(stored.getCreatedAt()), responseTask.getCreateAt());
    }

    @Test
    @Order(4)
    void testGetTaskByDifferentUserReturnsNotFound() throws Exception {
        mockMvc.perform(get("/api/v1/tasks/" + id)
                        .with(jwt().jwt(j -> j.subject("user2").claim("preferred_username", "user2").claim("tenant_id", "tenant-test")).authorities(new SimpleGrantedAuthority("ROLE_USER"))))
                .andExpect(status().isNotFound());
    }

    @Test
    @Order(5)
    void testUpdateTaskByDifferentUserReturnsNotFound() throws Exception {
        TaskCreateDto taskCreateDto = new TaskCreateDto("Hacked Title", "Hacked", false);

        mockMvc.perform(put("/api/v1/tasks/" + id)
                        .with(jwt().jwt(j -> j.subject("user2").claim("preferred_username", "user2").claim("tenant_id", "tenant-test")).authorities(new SimpleGrantedAuthority("ROLE_USER")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(taskCreateDto)))
                .andExpect(status().isNotFound());
    }

    @Test
    @Order(6)
    void testDeleteTaskByDifferentUserReturnsNotFound() throws Exception {
        mockMvc.perform(delete("/api/v1/tasks/" + id)
                        .with(jwt().jwt(j -> j.subject("user2").claim("preferred_username", "user2").claim("tenant_id", "tenant-test")).authorities(new SimpleGrantedAuthority("ROLE_USER"))))
                .andExpect(status().isNotFound());
    }

    @Test
    @Order(7)
    void testDeleteOwnTask() throws Exception {
        mockMvc.perform(delete("/api/v1/tasks/" + id)
                        .with(jwt().jwt(j -> j.subject("user1").claim("preferred_username", "user1").claim("tenant_id", "tenant-test")).authorities(new SimpleGrantedAuthority("ROLE_USER"))))
                .andExpect(status().isNoContent());
    }

    @Test
    @Order(8)
    void testDeleteTaskByAdmin() throws Exception {
        TaskCreateDto dto = new TaskCreateDto("Admin Delete Target", "Desc", false);
        MvcResult result = mockMvc.perform(post("/api/v1/tasks")
                        .with(jwt().jwt(j -> j.subject("user1").claim("preferred_username", "user1").claim("tenant_id", "tenant-test")).authorities(new SimpleGrantedAuthority("ROLE_USER")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(dto)))
                .andExpect(status().isCreated())
                .andReturn();
        TaskDto created = jsonMapper.readValue(result.getResponse().getContentAsString(), TaskDto.class);

        mockMvc.perform(delete("/api/v1/tasks/" + created.getId())
                        .with(jwt().jwt(j -> j.subject("admin").claim("preferred_username", "admin").claim("tenant_id", "tenant-test")).authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isNoContent());
    }

    @Test
    @Order(9)
    void testGetTaskNotFound() throws Exception {
        mockMvc.perform(get("/api/v1/tasks/99999")
                        .with(jwt().jwt(j -> j.subject("user1").claim("preferred_username", "user1").claim("tenant_id", "tenant-test")).authorities(new SimpleGrantedAuthority("ROLE_USER"))))
                .andExpect(status().isNotFound());
    }

    @Test
    @Order(10)
    void testFindTasksPaginated() throws Exception {
        taskRepository.deleteAll();

        for (int i = 1; i <= 3; i++) {
            TaskCreateDto dto = new TaskCreateDto("Task " + i, "Desc " + i, false);
            mockMvc.perform(post("/api/v1/tasks")
                    .with(jwt().jwt(j -> j.subject("user1").claim("preferred_username", "user1").claim("tenant_id", "tenant-test")).authorities(new SimpleGrantedAuthority("ROLE_USER")))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(jsonMapper.writeValueAsString(dto)));
        }

        mockMvc.perform(get("/api/v1/tasks")
                        .param("page", "0")
                        .param("size", "2")
                        .with(jwt().jwt(j -> j.subject("user1").claim("preferred_username", "user1").claim("tenant_id", "tenant-test")).authorities(new SimpleGrantedAuthority("ROLE_USER"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(2))
                .andExpect(jsonPath("$.totalElements").value(3))
                .andExpect(jsonPath("$.totalPages").value(2));
    }

    @Test
    @Order(11)
    void testFindTasksOnlyReturnsOwnedTasks() throws Exception {
        mockMvc.perform(get("/api/v1/tasks")
                        .with(jwt().jwt(j -> j.subject("user2").claim("preferred_username", "user2").claim("tenant_id", "tenant-test")).authorities(new SimpleGrantedAuthority("ROLE_USER"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(0))
                .andExpect(jsonPath("$.totalElements").value(0));
    }

    @Test
    @Order(12)
    void testCreateWithOversizedTitleReturnsBadRequest() throws Exception {
        TaskCreateDto dto = new TaskCreateDto("a".repeat(256), "Desc", false);

        mockMvc.perform(post("/api/v1/tasks")
                        .with(jwt().jwt(j -> j.subject("user1").claim("preferred_username", "user1").claim("tenant_id", "tenant-test")).authorities(new SimpleGrantedAuthority("ROLE_USER")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(dto)))
                .andExpect(status().isBadRequest());
    }

    @Test
    @Order(13)
    void testUpdateWithBlankTitleReturnsBadRequest() throws Exception {
        TaskCreateDto create = new TaskCreateDto("Valid Title", "Desc", false);
        MvcResult created = mockMvc.perform(post("/api/v1/tasks")
                        .with(jwt().jwt(j -> j.subject("user1").claim("preferred_username", "user1").claim("tenant_id", "tenant-test")).authorities(new SimpleGrantedAuthority("ROLE_USER")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(create)))
                .andExpect(status().isCreated())
                .andReturn();
        Long createdId = jsonMapper.readValue(created.getResponse().getContentAsString(), TaskDto.class).getId();

        // Update now validates like create: a blank title is a 400, not a persisted blank.
        TaskCreateDto blank = new TaskCreateDto("", "Desc", false);
        mockMvc.perform(put("/api/v1/tasks/" + createdId)
                        .with(jwt().jwt(j -> j.subject("user1").claim("preferred_username", "user1").claim("tenant_id", "tenant-test")).authorities(new SimpleGrantedAuthority("ROLE_USER")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(blank)))
                .andExpect(status().isBadRequest());
    }

    @Test
    @Order(14)
    void testAdminCanListAllTasksAcrossOwners() throws Exception {
        TaskCreateDto dto = new TaskCreateDto("Owned by user1", "desc", false);
        mockMvc.perform(post("/api/v1/tasks")
                        .with(jwt().jwt(j -> j.subject("user1").claim("preferred_username", "user1").claim("tenant_id", "tenant-test")).authorities(new SimpleGrantedAuthority("ROLE_USER")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(dto)))
                .andExpect(status().isCreated());

        // Admin (a different subject) sees user1's task via /all.
        mockMvc.perform(get("/api/v1/tasks/all")
                        .with(jwt().jwt(j -> j.subject("admin").claim("preferred_username", "admin").claim("tenant_id", "tenant-test")).authorities(
                                new SimpleGrantedAuthority("ROLE_USER"), new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[?(@.owner=='user1')].id").exists());
    }

    @Test
    @Order(15)
    void testNonAdminForbiddenFromListAll() throws Exception {
        // Reaches /all (not findTask/{id}); a non-admin is rejected by @PreAuthorize with 403.
        mockMvc.perform(get("/api/v1/tasks/all")
                        .with(jwt().jwt(j -> j.subject("user1").claim("preferred_username", "user1").claim("tenant_id", "tenant-test")).authorities(new SimpleGrantedAuthority("ROLE_USER"))))
                .andExpect(status().isForbidden());
    }

    // Threat #54: description is capped at DESCRIPTION_MAX on create and update.
    @Test
    @Order(16)
    void testDescriptionLengthIsCapped() throws Exception {
        var user = jwt().jwt(j -> j.subject("user1").claim("preferred_username", "user1").claim("tenant_id", "tenant-test"))
                .authorities(new SimpleGrantedAuthority("ROLE_USER"));
        String atLimit = "a".repeat(TaskCreateDto.DESCRIPTION_MAX);
        String overLimit = atLimit + "a";

        MvcResult created = mockMvc.perform(post("/api/v1/tasks").with(user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(new TaskCreateDto("long", atLimit, false))))
                .andExpect(status().isCreated())
                .andReturn();
        Long longId = jsonMapper.readValue(created.getResponse().getContentAsString(), TaskDto.class).getId();

        mockMvc.perform(post("/api/v1/tasks").with(user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(new TaskCreateDto("too long", overLimit, false))))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put("/api/v1/tasks/" + longId).with(user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonMapper.writeValueAsString(new TaskCreateDto("too long", overLimit, false))))
                .andExpect(status().isBadRequest());
    }

    // V11 backs the DTO limit for writes that skip validation.
    @Test
    @Order(17)
    void testDatabaseRejectsOverlongDescription() {
        Task task = new Task();
        task.setTitle("db too long");
        task.setDescription("a".repeat(TaskCreateDto.DESCRIPTION_MAX + 1));
        task.setOwner("user1");
        task.setTenantId("tenant-test");
        assertThrows(DataIntegrityViolationException.class, () -> taskRepository.saveAndFlush(task));
    }
}
