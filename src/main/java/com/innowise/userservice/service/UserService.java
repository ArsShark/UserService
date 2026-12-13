package com.innowise.userservice.service;

import com.innowise.userservice.dto.request.UserRequest;
import com.innowise.userservice.dto.response.UserResponse;
import com.innowise.userservice.dto.response.UserWithCardsResponse;
import com.innowise.userservice.entity.User;
import com.innowise.userservice.exception.EmailAlreadyExistsException;
import com.innowise.userservice.exception.UserNotFoundException;
import com.innowise.userservice.mapper.UserMapper;
import com.innowise.userservice.repository.UserRepository;
import com.innowise.userservice.repository.specification.UserSpecifications;
import com.innowise.userservice.config.CacheConfig;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import java.time.Clock;
import java.time.Instant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Business logic for users: uniqueness rules, transactions and conversion to DTOs.
 *
 * <p>The class is read-only by default; every method that writes opts in with
 * {@link Transactional}. Entities are converted to DTOs inside the transaction, because
 * open-in-view is disabled and lazy associations cannot be read after it ends.
 */
@Service
@Transactional(readOnly = true)
public class UserService {

  private static final Logger LOGGER = LoggerFactory.getLogger(UserService.class);

  private final UserRepository userRepository;
  private final UserMapper userMapper;
  private final Clock clock;

  public UserService(UserRepository userRepository, UserMapper userMapper, Clock clock) {
    this.userRepository = userRepository;
    this.userMapper = userMapper;
    this.clock = clock;
  }

  /**
   * Creates an active user without cards.
   *
   * @param request user data; the email is normalized before it is checked and stored
   * @return the created user
   * @throws EmailAlreadyExistsException if the normalized email is already used
   */
  @Transactional
  public UserResponse create(UserRequest request) {
    return create(request, null);
  }

  /**
   * Creates an active user without cards and remembers the registration id of the attempt that
   * created it. The Authentication Service sends the id so that it can delete the profile of a
   * failed registration even when it never learned the id of the profile (the answer was lost).
   *
   * @param request user data; the email is normalized before it is checked and stored
   * @param registrationId the id of the attempt to register, or {@code null} for a profile that
   *     is not created by a registration
   * @return the created user
   * @throws EmailAlreadyExistsException if the normalized email is already used
   */
  @Transactional
  public UserResponse create(UserRequest request, UUID registrationId) {
    String email = EmailNormalizer.normalize(request.email());
    if (userRepository.existsByEmail(email)) {
      throw new EmailAlreadyExistsException();
    }
    User user = userMapper.toEntity(request);
    user.setEmail(email);
    user.setRegistrationId(registrationId);
    User saved = userRepository.save(user);
    LOGGER.info("Created user with id {}", saved.getId());
    return userMapper.toResponse(saved);
  }

  /**
   * Returns a user together with all of its cards.
   *
   * <p>The result is cached by user id in the {@code users} cache. The entry is evicted when the
   * user is updated, activated, deactivated or deleted, and when one of its cards changes.
   *
   * @param id user id
   * @return the user with cards
   * @throws UserNotFoundException if there is no such user
   */
  @Cacheable(cacheNames = CacheConfig.USERS, key = "#id")
  public UserWithCardsResponse getById(Long id) {
    User user = userRepository.findByIdWithCards(id)
      .orElseThrow(() -> new UserNotFoundException(id));
    return userMapper.toResponseWithCards(user);
  }

  /**
   * Finds a user by email. The Order Service uses it to turn the email of an access token into a
   * profile.
   *
   * <p>The email is normalized like on creation, so the lookup does not depend on the case or on
   * surrounding spaces. An inactive user is returned too, with its flag. The answer has no cards
   * and is not cached: the cache is keyed by user id.
   *
   * @param email an email as the caller knows it
   * @return the user without cards
   * @throws UserNotFoundException if nobody has this email; the message does not contain it
   */
  public UserResponse getByEmail(String email) {
    return userRepository.findByEmail(EmailNormalizer.normalize(email))
      .map(userMapper::toResponse)
      .orElseThrow(UserNotFoundException::forEmail);
  }

  /**
   * Finds a user by id for another service. The Order Service uses it to show the owner of an
   * order: the id comes from the access token, so it does not change when the user changes the
   * email.
   *
   * <p>An inactive user is returned too, with its flag. The answer has no cards and is not
   * cached here: {@link #getById} is the cached read with cards, and the caller of this method
   * keeps a cache of its own.
   *
   * @param id user id
   * @return the user without cards
   * @throws UserNotFoundException if there is no such user
   */
  public UserResponse getProfileById(Long id) {
    return userRepository.findById(id)
      .map(userMapper::toResponse)
      .orElseThrow(() -> new UserNotFoundException(id));
  }

  /**
   * Returns a page of users, optionally filtered by name and surname.
   *
   * @param name text the name must contain (ignoring case), {@code null} or blank for any
   * @param surname text the surname must contain (ignoring case), {@code null} or blank for any
   * @param pageable paging and sorting
   * @return the requested page, without cards
   */
  public Page<UserResponse> getAll(String name, String surname, Pageable pageable) {
    return userRepository.findAll(UserSpecifications.matches(name, surname), pageable)
      .map(userMapper::toResponse);
  }

  /**
   * Replaces name, surname, birth date and email of a user. The active flag and the cards are
   * not changed.
   * Evicts the user from the cache.
   *
   * @param id user id
   * @param request new user data
   * @return the updated user
   * @throws UserNotFoundException if there is no such user
   * @throws EmailAlreadyExistsException if the new email belongs to another user
   */
  @CacheEvict(cacheNames = CacheConfig.USERS, key = "#id")
  @Transactional
  public UserResponse update(Long id, UserRequest request) {
    User user = getUserOrThrow(id);
    String email = EmailNormalizer.normalize(request.email());
    if (!email.equals(user.getEmail()) && userRepository.existsByEmail(email)) {
      throw new EmailAlreadyExistsException();
    }
    userMapper.updateEntity(request, user);
    user.setEmail(email);
    // Flush now: updatedAt is filled by auditing on flush, and the response must contain it.
    User saved = userRepository.saveAndFlush(user);
    LOGGER.info("Updated user with id {}", id);
    return userMapper.toResponse(saved);
  }

  /**
   * Activates or deactivates a user. The cards keep their own active flags.
   * Evicts the user from the cache.
   *
   * @param id user id
   * @param active the new value of the flag
   * @return the user after the change
   * @throws UserNotFoundException if there is no such user
   */
  @CacheEvict(cacheNames = CacheConfig.USERS, key = "#id")
  @Transactional
  public UserResponse setActive(Long id, boolean active) {
    int updatedRows = userRepository.updateActiveById(id, active, Instant.now(clock));
    if (updatedRows == 0) {
      throw new UserNotFoundException(id);
    }
    LOGGER.info("Set active={} for user with id {}", active, id);
    // The bulk update cleared the persistence context, so this read returns the new state.
    return userMapper.toResponse(getUserOrThrow(id));
  }

  /**
   * Deletes a user together with its cards.
   * Evicts the user from the cache.
   *
   * @param id user id
   * @throws UserNotFoundException if there is no such user
   */
  @CacheEvict(cacheNames = CacheConfig.USERS, key = "#id")
  @Transactional
  public void delete(Long id) {
    User user = getUserOrThrow(id);
    userRepository.delete(user);
    LOGGER.info("Deleted user with id {}", id);
  }

  /**
   * Deletes the profile that was created with the given registration id, together with its
   * cards. The Authentication Service uses it to undo a registration, also when the answer of
   * the creation was lost and it does not know the id of the profile. The registration id
   * belongs to one attempt, so no other profile can be affected, not even one with the same
   * email.
   *
   * <p>The cache entry of the deleted user is evicted after the commit. The cache key is the id
   * of the user, which the caller of this method does not have, so the method returns it and the
   * annotation reads it from the result.
   *
   * @param registrationId the id that was sent with the creation
   * @return the id of the deleted user
   * @throws UserNotFoundException if no profile was created with this id (the caller treats that
   *     as "already gone")
   */
  @CacheEvict(cacheNames = CacheConfig.USERS, key = "#result")
  @Transactional
  public Long deleteByRegistrationId(UUID registrationId) {
    User user = userRepository.findByRegistrationId(registrationId)
      .orElseThrow(UserNotFoundException::forRegistration);
    Long id = user.getId();
    userRepository.delete(user);
    LOGGER.info("Deleted user with id {} (undoing registration {})", id, registrationId);
    return id;
  }

  private User getUserOrThrow(Long id) {
    return userRepository.findById(id).orElseThrow(() -> new UserNotFoundException(id));
  }
}
