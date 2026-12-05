package com.example.animequiz.dto;

/**
 * Request body for changing the password of the authenticated user.
 */
public record PasswordChangeRequest(String username, String currentPassword, String newPassword) {}
